package dev.rail8.jq.internal.explain;

import dev.rail8.jq.query.analysis.Facts;
import dev.rail8.jq.query.analysis.Licence;
import dev.rail8.jq.query.analysis.Numbering;
import dev.rail8.jq.query.compile.Executable;
import dev.rail8.jq.query.compile.Frozen;
import dev.rail8.jq.query.compile.Nesting;
import dev.rail8.jq.query.compile.StackUnits;
import dev.rail8.jq.query.ir.Call;
import dev.rail8.jq.query.ir.Function;
import dev.rail8.jq.query.ir.Node;
import dev.rail8.jq.query.ir.ParamCall;
import dev.rail8.jq.query.ir.PathOf;
import dev.rail8.jq.query.ir.Source;
import dev.rail8.jq.query.ir.Update;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The text of {@code JqFilter.explain()}: the main tree, then each function of the frozen program by its place, one
 * line per node. Unstable and outside semver. The program, the ids and the groups are query-core's ({@link Frozen},
 * {@link Numbering}, {@link dev.rail8.jq.query.analysis.CallGraph CallGraph}); the printer keeps none of its own.
 *
 * <ul>
 *   <li>A node line is {@code <function> <id> <kind> <start>..<end>}, then its facts as {@code name=value}. The function
 *       is {@code main} or {@code fn<place>}; the id is the node's freeze id, which numbers the body's nodes from 0 in
 *       pre-order, a node before its parts in their order; the span is the node's source.
 *   <li>A Call shows its kind, {@code call=<PLAIN|RECURSIVE|TAIL_SELF|TAIL_GROUP>}: a tail kind for a tail call, which
 *       only the optimised compile stores; RECURSIVE for any other call from a function into its recursive group, the
 *       functions that can reach each other through calls; PLAIN for every other call, each call from main among
 *       them. Then {@code callee=fn<place>}. A ParamCall shows {@code param=<j>}.
 *   <li>Every node line shows its cardinality, {@code card=<NONE|ONE|AT_MOST_ONE|MANY>}, then whether it may
 *       break out, {@code breaks=<true|false>}, then its run form, {@code form=<push|value>}. An Update or a PathOf
 *       then shows its path shape, {@code shape=<FIXED|WALK|TRACKED>}. Then a node whose in-place licence is not NONE
 *       shows it: {@code own=OWNS} or {@code own=OWN}, or {@code own=<INHERITS|SOLE|STRINGS|RETIRES>@<id>} with the
 *       freeze id of the loop whose owner it uses; a SOLE MODIFY Update whose right side is licensed on the old leaf
 *       then shows {@code rhs=SOLE}. A loop whose main walk failed shows {@code esc=<id>}, the first node the walk
 *       escaped at.
 *   <li>Each function's lines follow its function line, {@code function fn<place> <name>/<arity> <start>..<end>
 *       closures=<n> values=<m> emitDepth=<d>}; a copy's line shows {@code copyOf=fn<o>}, the original it was made
 *       from, before its {@code emitDepth}, and has the original's name.
 *   <li>The stack units: a Call shows {@code units=<w>}, its whole {@code w}, and a ParamCall
 *       {@code units=<u>}, its descent and rise; a function line and the root line of each closure argument show
 *       {@code emitDepth=<d>}, its leaf-emit depth; and a closing line {@code stack units filter callFreeDepth=<D_f>
 *       starterUnits=<T> bytesPerUnit=<b> reserve=<bytes> specialised=<spent> refused=<keys>} ends the text, the last
 *       two the nodes the built copies hold and the keys refused, both 0 in the conservative compile.
 * </ul>
 */
public final class Explain {
  private static final String MAIN = "main";

  private Explain() {}

  /**
   * The text of the program {@code executable} froze ({@link Executable#frozen()}), whose original function at place i
   * jq names {@code names.get(i)}, with its facts, run forms and frames; a copy has its original's name.
   */
  public static String of(Executable executable, List<String> names) {
    Frozen frozen = executable.frozen();
    Nesting nesting = executable.nesting();
    Numbering numbering = frozen.numbering();
    List<Function> functions = frozen.program().functions();
    int[] origin = frozen.origin();
    StringBuilder text = new StringBuilder();
    body(text, MAIN, -1, numbering, executable);
    for (int place = 0; place < functions.size(); place++) {
      Function f = functions.get(place);
      text.append("function ").append(function(place)).append(' ').append(names.get(origin[place])).append(' ').append(span(f.source()));
      text.append(" closures=").append(f.closures()).append(" values=").append(f.values());
      if (origin[place] != place) {
        text.append(" copyOf=").append(function(origin[place]));
      }
      text.append(" emitDepth=").append(nesting.emitDepth(place)).append('\n');
      body(text, function(place), place, numbering, executable);
    }
    text.append("stack units filter callFreeDepth=").append(nesting.callFreeDepth()).append(" starterUnits=").append(nesting.starterUnits());
    text.append(" bytesPerUnit=").append(StackUnits.bytesPerUnit()).append(" reserve=").append(StackUnits.reserve());
    text.append(" specialised=").append(frozen.specialised()).append(" refused=").append(frozen.refused()).append('\n');
    return text.toString();
  }

  /** The lines of the body of function {@code place}, or of main for -1, by freeze id. */
  private static void body(StringBuilder text, String name, int place, Numbering numbering, Executable executable) {
    Facts facts = executable.facts();
    Nesting nesting = executable.nesting();
    List<Node> nodes = numbering.nodes(place);
    // The closure arguments of the Calls met before this node: a Call comes before its parts in pre-order.
    Set<Node> closures = Collections.newSetFromMap(new IdentityHashMap<>());
    for (int id = 0; id < nodes.size(); id++) {
      Node node = nodes.get(id);
      text.append(name).append(' ').append(id).append(' ').append(node.getClass().getSimpleName());
      text.append(' ').append(span(node.source()));
      if (node instanceof Call c) {
        text.append(" call=").append(executable.callKind(place, id)).append(" callee=").append(function(c.fn()));
        text.append(" units=").append(nesting.units(c));
        closures.addAll(c.closures());
      } else if (node instanceof ParamCall p) {
        text.append(" param=").append(p.param()).append(" units=").append(nesting.units(p));
      }
      if (closures.contains(node)) {
        text.append(" emitDepth=").append(nesting.emitDepth(node));
      }
      text.append(" card=").append(facts.cardinality(place, id));
      text.append(" breaks=").append(facts.mayBreakOut(place, id));
      text.append(" form=").append(executable.form(place, id).name().toLowerCase(Locale.ROOT));
      if (node instanceof Update || node instanceof PathOf) {
        text.append(" shape=").append(facts.shape(place, id));
      }
      Licence licence = facts.licence(place, id);
      if (licence == Licence.OWNS || licence == Licence.OWN) {
        text.append(" own=").append(licence);
      } else if (licence != Licence.NONE) {
        text.append(" own=").append(licence).append('@').append(facts.activation(place, id));
      }
      if (facts.rhsSole(place, id)) {
        text.append(" rhs=SOLE");
      }
      if (facts.escape(place, id) >= 0) {
        text.append(" esc=").append(facts.escape(place, id));
      }
      text.append('\n');
    }
  }

  private static String function(int place) {
    return "fn" + place;
  }

  private static String span(Source source) {
    return source.start() + ".." + source.end();
  }
}
