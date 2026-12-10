package dev.rail8.runtime.refusal;

/**
 * The code of each failure the platform says in its own phrase (namespace {@code platform}), beside its English text: a
 * message's failure as it is recorded, or a send a connection cannot serve. A code is kebab-case and names one reason; once
 * shipped it keeps its name, its placeholders and their meaning. Each constant names the values its phrase carries; a client
 * shows its own words for a code it knows, with those values, and the English text for one it does not.
 *
 * @since 0.5
 */
public enum FailureCode {

    // --- a connection that cannot serve a send, each with {connection}

    /** The connection is not set in the environment. */
    CANNOT_SERVE_UNSET("cannot-serve-unset"),
    /** The connection was stopped {@code by} someone {@code at} an instant. */
    CANNOT_SERVE_STOPPED("cannot-serve-stopped"),
    /** The connection's {@code count} old producers are still closing {@code after} the attempt's time. */
    CANNOT_SERVE_CLOSING("cannot-serve-closing"),
    /** The connection is of {@code adapter}, the step expects {@code expected}. */
    CANNOT_SERVE_ADAPTER("cannot-serve-adapter"),
    /** The connection's settings are incomplete: each field and its problem, {@code field1}, {@code code1} and on. */
    CANNOT_SERVE_INCOMPLETE("cannot-serve-incomplete"),
    /** The connection is mocked, and this node serves no mocked connection yet. */
    CANNOT_SERVE_MOCKED("cannot-serve-mocked"),
    /** The environment's connections were left out: their binding is not verified. */
    CANNOT_SERVE_BINDING("cannot-serve-binding"),
    /** The environment's connections were left out: their stored {@code format} is not one this node reads. */
    CANNOT_SERVE_FORMAT("cannot-serve-format"),
    /** The environment's connections were left out: it holds mocks where mocks are refused. */
    CANNOT_SERVE_MOCKS_REFUSED("cannot-serve-mocks-refused"),
    /** No component serves the connection's {@code adapter} on this node. */
    CANNOT_SERVE_NO_ADAPTER("cannot-serve-no-adapter"),
    /** The connection's adapter does not serve the {@code direction} of the step. */
    CANNOT_SERVE_DIRECTION("cannot-serve-direction"),
    /** A {@code setting} names a {@code secret} that is not set. */
    CANNOT_SERVE_SECRET_UNSET("cannot-serve-secret-unset"),
    /** A {@code setting} names a {@code secret} of {@code kind}, where it takes one of {@code kinds}. */
    CANNOT_SERVE_SECRET_KIND("cannot-serve-secret-kind"),
    /** A {@code setting} names a {@code secret} sealed with a {@code key} this node does not hold. */
    CANNOT_SERVE_SECRET_SEALED("cannot-serve-secret-sealed"),
    /** The connection's producer could not be built: the {@code exception}'s name. */
    CANNOT_SERVE_UNBUILT("cannot-serve-unbuilt"),

    // --- a run

    /** The run's time limit passed {@code after} its length; its cause is what the step was doing. */
    STEP_TIMED_OUT("step-timed-out"),
    /** A failure that says no phrase, as its {@code text}: the cause of another phrase. */
    FAILURE_TEXT("failure-text"),
    /** The {@code message} was claimed {@code attempts} times, more than its {@code bound} hand-outs. */
    RETRIES_EXHAUSTED("retries-exhausted"),

    // --- the built-in steps

    /** A {@code validate} {@code step}'s {@code expression} was false. */
    VALIDATION_FAILED("validation-failed"),
    /** A {@code setProp} step's {@code expression} selected nothing for its {@code prop}, and the step has no default. */
    SETPROP_NONE("setprop-none"),
    /** A {@code setProp} step's {@code expression} selected {@code count} items for its {@code prop}, which holds one. */
    SETPROP_MANY("setprop-many"),
    /** A {@code setProp} step's value for its {@code prop} is {@code length} characters long, over 256. */
    SETPROP_LONG("setprop-long"),
    /** A step would set a {@code key} to a value {@code length} characters long, over 256. */
    KEY_LONG("key-long"),
    /** A {@code to} {@code step} routes by a {@code prop} that is not set. */
    ROUTE_PROP_UNSET("route-prop-unset"),
    /** A {@code to} {@code step}'s {@code prop} has a {@code value} none of its {@code endpoints} takes. */
    ROUTE_NO_ENDPOINT("route-no-endpoint"),
    /** The {@code message} was not sent {@code to} its target: the node's fence is closed. */
    SEND_FENCED("send-fenced"),
    /** The {@code message} was not sent {@code to} its target: its deadline passed. */
    SEND_DEADLINE_PASSED("send-deadline-passed"),
    /** The {@code message}'s send {@code to} its target was abandoned, still open when the node's fence closed. */
    SEND_ABANDONED("send-abandoned"),
    /** The {@code message}'s send {@code to} its target failed while the node's fence was closed; its cause is that failure. */
    SEND_FAILED_FENCED("send-failed-fenced");

    private final String code;

    FailureCode(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    @Override
    public String toString() {
        return code;
    }
}
