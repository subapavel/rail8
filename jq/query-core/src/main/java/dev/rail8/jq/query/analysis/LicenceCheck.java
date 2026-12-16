package dev.rail8.jq.query.analysis;

import dev.rail8.jq.query.ir.Advance;
import dev.rail8.jq.query.ir.Call;
import dev.rail8.jq.query.ir.Foreach;
import dev.rail8.jq.query.ir.Identity;
import dev.rail8.jq.query.ir.Intrinsic;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.PathOf;
import dev.rail8.jq.query.ir.Pipe;
import dev.rail8.jq.query.ir.Reduce;
import dev.rail8.jq.query.ir.Update;
import dev.rail8.jq.query.ir.Var;
import dev.rail8.jq.query.run.InPlace;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The check of the licence tables against what the backend relies on, run as an assertion when the facts are made, so
 * a test that compiles a program fails on a table that breaks it. It finds each node's region and path mode from the
 * IR alone, by a walk of its own, and checks:
 *
 * <ul>
 *   <li>every Update is OWN or SOLE, and an in-place Intrinsic STRINGS or SOLE inside a loop's region and NONE outside;
 *   <li>SOLE, INHERITS and a licensed right side only in the optimised compile and only inside an OWNS loop's region,
 *       with the activation naming that loop; a SOLE Update's shape FIXED or WALK; an INHERITS Reduce's init its input;
 *   <li>a loop OWNS exactly when its region, with those of the Reduces that inherit from it, holds a site or a SOLE
 *       Update, and no entry naming a loop that is not OWNS;
 *   <li>an OWNS Foreach's emit node and an impure forwarding Intrinsic in an OWNS region retire, and nothing else does;
 *   <li>nothing in path mode holds a licence but an Update's OWN;
 *   <li>no Var names a loop's state slot, so the chain is reached through the loop state alone.
 * </ul>
 */
final class LicenceCheck {
  private LicenceCheck() {}

  /** Whether the licences of {@code facts} hold for every body {@code numbering} numbers; throws on the first that does not. */
  static boolean holds(Numbering numbering, Facts facts, boolean optimised) {
    for (int body = -1; body < numbering.functions(); body++) {
      body(numbering, facts, body, optimised);
    }
    return true;
  }

  /** A node to check: its id, the loop whose region holds it or -1, whether it is in path mode, and its parent's id. */
  private record At(int id, int region, boolean path, int parent) {}

  private static void body(Numbering numbering, Facts facts, int body, boolean optimised) {
    List<Node> nodes = numbering.nodes(body);
    Set<Integer> stateSlots = new HashSet<>();
    for (Node node : nodes) {
      if (node instanceof Reduce r) {
        stateSlots.add(r.slot());
      } else if (node instanceof Foreach f) {
        stateSlots.add(f.slot());
      }
    }
    int[] counts = new int[nodes.size()];
    Deque<At> pending = new ArrayDeque<>();
    pending.push(new At(0, -1, false, -1));
    while (!pending.isEmpty()) {
      At at = pending.pop();
      int id = at.id();
      Node node = nodes.get(id);
      Licence licence = facts.licence(body, id);
      int activation = facts.activation(body, id);
      boolean rhs = facts.rhsSole(body, id);
      boolean inRegion = !at.path() && at.region() >= 0;
      String where = (body < 0 ? "main" : "fn" + body) + " " + id + " " + node.getClass().getSimpleName() + ": " + licence + "@" + activation;
      check(!rhs || (licence == Licence.SOLE && node instanceof Update u && u.kind() == Update.Kind.MODIFY && optimised), where, "rhs=SOLE only on a SOLE MODIFY Update");
      switch (node) {
        case Reduce _, Foreach _ -> {
          if (at.path()) {
            check(licence == Licence.NONE && activation == -1, where, "a loop in path mode is NONE");
          } else if (licence == Licence.INHERITS) {
            check(optimised && node instanceof Reduce && nodes.get(id + 1) instanceof Identity, where, "an INHERITS Reduce, optimised, whose init is its input");
            check(inRegion && activation == at.region() && facts.licence(body, at.region()) == Licence.OWNS, where, "an INHERITS Reduce names the OWNS loop whose region holds it");
          } else {
            check(licence == Licence.NONE || licence == Licence.OWNS, where, "a loop is NONE, OWNS or INHERITS");
            check(activation == (licence == Licence.OWNS ? id : -1), where, "an OWNS loop's activation is its own id, and a NONE loop has none");
          }
        }
        case Update u -> {
          if (licence == Licence.SOLE) {
            Shape shape = facts.shape(body, id);
            check(optimised && inRegion && activation == at.region(), where, "a SOLE Update names the loop whose region holds it, in the optimised compile");
            check(shape == Shape.FIXED || shape == Shape.WALK, where, "a SOLE Update is FIXED or WALK");
            counts[at.region()]++;
          } else {
            check(licence == Licence.OWN && activation == -1, where, "an Update is OWN or SOLE");
          }
          check(u.kind() == Update.Kind.MODIFY || !rhs, where, "an ASSIGN has no licensed right side");
        }
        case Intrinsic i when i.op().form() instanceof InPlace -> {
          if (inRegion) {
            check((licence == Licence.STRINGS || (licence == Licence.SOLE && optimised)) && activation == at.region(), where, "a site in a region is STRINGS or SOLE and names its loop");
            counts[at.region()]++;
          } else {
            check(licence == Licence.NONE && activation == -1, where, "a site outside every region is NONE");
          }
        }
        case Intrinsic i when i.op().facts().forwards() && !i.op().facts().pure() -> retires(facts, body, at, licence, activation, where);
        case Pipe p when p.left() instanceof Advance a && emits(nodes, at, a) -> retires(facts, body, at, licence, activation, where);
        case Advance a when emits(nodes, at, a) && !(at.parent() >= 0 && nodes.get(at.parent()) instanceof Pipe p && p.left() == a) ->
            retires(facts, body, at, licence, activation, where);
        case Var v -> {
          check(!stateSlots.contains(v.slot()), where, "no Var names a loop's state slot");
          check(licence == Licence.NONE && activation == -1, where, "a Var holds no licence");
        }
        default -> check(licence == Licence.NONE && activation == -1, where, "a node of no licensed kind is NONE");
      }
      List<Node> parts = Numbering.parts(node);
      for (int k = parts.size() - 1; k >= 0; k--) {
        int part = numbering.id(parts.get(k));
        int region = at.region();
        boolean path = at.path();
        switch (node) {
          case Reduce _, Foreach _ -> {
            if (k == 1 && !path && licence != Licence.INHERITS) {
              region = id;
            }
          }
          case Call c -> {
            if (k < c.closures().size()) {
              region = -1;
            }
          }
          case PathOf _ -> path = true;
          case Update _ -> path |= k == 0;
          default -> {
            // Every other part shares its node's region and mode.
          }
        }
        pending.push(new At(part, region, path, id));
      }
    }
    for (int id = 0; id < nodes.size(); id++) {
      Node node = nodes.get(id);
      if ((node instanceof Reduce || node instanceof Foreach) && facts.licence(body, id) != Licence.INHERITS) {
        boolean owns = facts.licence(body, id) == Licence.OWNS;
        check(owns == (counts[id] > 0), (body < 0 ? "main" : "fn" + body) + " " + id, "a loop is OWNS exactly when its region holds a site or a SOLE Update");
      }
    }
  }

  /** Whether the Advance {@code a} is the step of the Foreach whose region holds the node at {@code at}. */
  private static boolean emits(List<Node> nodes, At at, Advance a) {
    return !at.path() && at.region() >= 0 && nodes.get(at.region()) instanceof Foreach f && f.slot() == a.slot();
  }

  /** A retire point: RETIRES naming its loop when that loop is OWNS, NONE otherwise. */
  private static void retires(Facts facts, int body, At at, Licence licence, int activation, String where) {
    boolean owns = !at.path() && at.region() >= 0 && facts.licence(body, at.region()) == Licence.OWNS;
    check(owns ? licence == Licence.RETIRES && activation == at.region() : licence == Licence.NONE && activation == -1, where, "a retire names its OWNS loop, and only that");
  }

  private static void check(boolean holds, String where, String rule) {
    if (!holds) {
      throw new AssertionError("licence check: " + where + ": " + rule);
    }
  }
}
