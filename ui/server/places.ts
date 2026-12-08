import type { IncomingMessage } from 'node:http';
import { isNoPlace, isSessionRefused, NoPlace, nodeFor, SESSION_CALL_MS } from './session.ts';

// The admission of the UI's server outside development: how many calls to the node may be under way at once, how long a
// call waits for a place, and how many bytes of large bodies it holds at once. Every limit is a constant.

/** Runs `run` once after `ms` milliseconds; the function it returns cancels that. Injected, so tests use a fake. */
export interface Timer {
  after(ms: number, run: () => void): () => void;
}

/** The calls to the node that carry no session, the logins, that may be under way at once. */
export const LOGIN_PLACES = 16;

/** The other calls to the node that may be under way at once. */
export const CALL_PLACES = 64;

/** How long a call waits for a place before it is answered 503 `busy`. */
export const PLACE_WAIT_MS = 2_000;

/** The most bytes of bodies above the proxy's usual limit held at once. */
export const LARGE_BODIES_MAX_BYTES = 16 * 1024 * 1024;

/** A call to the node gave an answer other than 200 to the confirmation of a session: its status. */
export class NotConfirmed extends Error {
  readonly status: number;

  constructor(status: number) {
    super(`the node answered the confirmation of a session with ${status}`);
    this.status = status;
  }
}

/** What the UI's server outside development admits: the calls to the node, and the large bodies it holds. */
export interface Places {
  /**
   * The node's client of the session gate and the proxy. Each call takes a place of its pool when it is sent, a login's
   * (a call without `Authorization`) of {@link LOGIN_PLACES}, any other's of {@link CALL_PLACES}, and gives it back when
   * the node's answer has ended, was cancelled or failed, or the call's signal ended it. A call that finds no place waits
   * for one, in the order of arrival, at most {@link PLACE_WAIT_MS}; then it rejects with a {@link NoPlace}. A call whose
   * signal ends while it waits leaves the line and is never sent.
   */
  send: typeof fetch;
  /** Holds `bytes` of {@link LARGE_BODIES_MAX_BYTES}: the function that gives them back, or undefined when they do not fit. */
  hold(bytes: number): (() => void) | undefined;
  /**
   * Has the node confirm the session of `req`, which the gate has admitted: `GET /admin/me`, a call of {@link send}
   * that ends with `signal` or after {@link SESSION_CALL_MS}. It resolves on 200; it rejects with the session's refusal,
   * a {@link NoPlace}, a {@link NotConfirmed} for another status, or the call's failure, which it hands to `quiet` too.
   */
  confirm(req: IncomingMessage, signal: AbortSignal): Promise<void>;
}

/** Statuses whose answers have no body. */
const NO_BODY = new Set([101, 103, 204, 205, 304]);

/** One pool of places: those free, and the calls waiting for one, oldest first. */
class Pool {
  private free: number;
  private readonly timer: Timer;
  private readonly line: { given: () => void }[] = [];

  constructor(size: number, timer: Timer) {
    this.free = size;
    this.timer = timer;
  }

  /** A place: resolves when one is free, rejects with a {@link NoPlace} after the wait, or with the reason `signal` ended with. */
  take(signal: AbortSignal | undefined): Promise<void> {
    if (signal?.aborted) return Promise.reject(signal.reason);
    if (this.free > 0) {
      this.free--;
      return Promise.resolve();
    }
    return new Promise((resolve, reject) => {
      const waiter = {
        given: () => {
          cancel();
          signal?.removeEventListener('abort', left);
          resolve();
        },
      };
      const leave = (why: unknown) => {
        this.line.splice(this.line.indexOf(waiter), 1);
        signal?.removeEventListener('abort', left);
        reject(why);
      };
      const left = () => {
        cancel();
        leave(signal?.reason);
      };
      const cancel = this.timer.after(PLACE_WAIT_MS, () => leave(new NoPlace()));
      signal?.addEventListener('abort', left, { once: true });
      this.line.push(waiter);
    });
  }

  /** Gives a place back: to the oldest call waiting, or to the free ones. */
  give(): void {
    const next = this.line.shift();
    if (next === undefined) this.free++;
    else next.given();
  }
}

/** `answer` whose place is given back once, by `release`, when its body has ended, failed or was cancelled. */
function releasing(answer: Response, release: () => void): Response {
  if (answer.body === null || NO_BODY.has(answer.status)) {
    void answer.body?.cancel().catch(() => undefined);
    release();
    return answer;
  }
  const reader = answer.body.getReader();
  const body = new ReadableStream<Uint8Array>({
    async pull(controller) {
      try {
        const { done, value } = await reader.read();
        if (done) {
          release();
          controller.close();
        } else controller.enqueue(value);
      } catch (failed) {
        release();
        controller.error(failed);
      }
    },
    cancel(reason) {
      release();
      return reader.cancel(reason);
    },
  });
  return new Response(body, { status: answer.status, statusText: answer.statusText, headers: answer.headers });
}

/**
 * The admission of one server over `send`, the one client of the node at `target`. `timer` runs the waits; `deadline`
 * makes the signal that ends a confirmation; `quiet` is handed every confirmation that failed.
 */
export function placesOf(options: {
  send: typeof fetch;
  target: string;
  timer: Timer;
  deadline: (ms: number) => AbortSignal;
  quiet: (failed: unknown) => void;
}): Places {
  const logins = new Pool(LOGIN_PLACES, options.timer);
  const calls = new Pool(CALL_PLACES, options.timer);
  let held = 0;

  const send: typeof fetch = async (input, init = {}) => {
    const pool = new Headers(init.headers).has('authorization') ? calls : logins;
    const signal = init.signal ?? undefined;
    await pool.take(signal);
    let given = false;
    const release = () => {
      if (given) return;
      given = true;
      signal?.removeEventListener('abort', release);
      pool.give();
    };
    signal?.addEventListener('abort', release, { once: true });
    try {
      return releasing(await options.send(input, init), release);
    } catch (failed) {
      release();
      throw failed;
    }
  };

  return {
    send,
    hold(bytes) {
      if (held + bytes > LARGE_BODIES_MAX_BYTES) return undefined;
      held += bytes;
      let given = false;
      return () => {
        if (given) return;
        given = true;
        held -= bytes;
      };
    },
    async confirm(req, signal) {
      const node = nodeFor(req, options.target, send);
      let answer: Response;
      try {
        answer = await node.send(new URL('/admin/me', node.target), {
          headers: { accept: 'application/json' },
          signal: AbortSignal.any([signal, options.deadline(SESSION_CALL_MS)]),
        });
      } catch (failed) {
        if (!isNoPlace(failed) && !isSessionRefused(failed)) options.quiet(failed);
        throw failed;
      }
      await answer.body?.cancel().catch(() => undefined);
      if (answer.status !== 200) throw new NotConfirmed(answer.status);
    },
  };
}
