package dev.rail8.api.adapter;

/**
 * A login method a protocol carries. A later method is a new constant, which reaches only an adapter that declared it.
 *
 * @since 0.5
 */
public enum Login { NONE, BASIC, API_KEY, BEARER, CLIENT_CERTIFICATE, OAUTH2_CLIENT, SSH_KEY }
