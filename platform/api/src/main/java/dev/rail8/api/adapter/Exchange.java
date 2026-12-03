package dev.rail8.api.adapter;

/**
 * What a side exchanges with its partner for one message: the message only, a request with its reply, or either. On the
 * receive side it decides the delivery modes a flow may use; on the send side whether a send ends with
 * {@link Dispatch#sent} or with {@link Dispatch#reply}.
 *
 * @since 0.5
 */
public enum Exchange { ONE_WAY, REQUEST_REPLY, BOTH }
