package dev.rail8.mapping.runtime;

import dev.rail8.mapping.serializer.XmlSerializer;
import dev.rail8.mapping.xdm.QueueBlock;
import java.time.OffsetDateTime;
import java.util.function.Supplier;

/**
 * The dynamic context of one mapping run: the projected source queues, the variables as slots, the
 * output, and the run's time. The compiled nodes find everything here by index, never by name.
 */
final class Frame {

  /** The source queues by their index in the projection plan. */
  final QueueBlock[] queues;

  final Tracer tracer;
  private final System.Logger logger;
  final XmlSerializer out;

  /** The {@code INTEGER} variables (slot numbers) by slot. */
  final long[] integers;

  /** The {@code STRING} variables (slot values) by slot. */
  final String[] strings;

  /**
   * The block of each {@code TargetSlots}' queue and of each generating block once it is evaluated,
   * else null.
   */
  final QueueBlock[] targetQueues;

  /**
   * The time the run started at, fixed for the whole run: its offset is the run's time zone, the
   * zone a date without an offset is read in and every date is written in.
   */
  final OffsetDateTime now;

  Frame(
      QueueBlock[] queues,
      Tracer tracer,
      XmlSerializer out,
      int integerSlotCount,
      int stringSlotCount,
      int targetQueueCount,
      OffsetDateTime now) {
    this(queues, tracer, out, integerSlotCount, stringSlotCount, targetQueueCount, now, null);
  }

  Frame(
      QueueBlock[] queues,
      Tracer tracer,
      XmlSerializer out,
      int integerSlotCount,
      int stringSlotCount,
      int targetQueueCount,
      OffsetDateTime now,
      System.Logger logger) {
    this.queues = queues;
    this.tracer = tracer;
    this.out = out;
    this.integers = new long[integerSlotCount];
    this.strings = new String[stringSlotCount];
    this.targetQueues = new QueueBlock[targetQueueCount];
    this.now = now;
    this.logger = logger;
  }

  /** Compiled nodes call the invocation's emitter only at its enabled levels. */
  void log(System.Logger.Level level, Supplier<String> message) {
    if (logger != null && logger.isLoggable(level)) logger.log(level, message);
  }
}
