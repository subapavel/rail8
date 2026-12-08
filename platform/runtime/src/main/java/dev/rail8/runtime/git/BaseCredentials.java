package dev.rail8.runtime.git;

import dev.rail8.api.Secret;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.URIish;

import java.net.URI;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The user and the token of one git operation, for the base's scheme, host and port only: read at the first request the host asks
 * credentials for, after the check of its origin, and held by this operation's transport alone.
 */
final class BaseCredentials extends CredentialsProvider {

    private final URI base;
    private final Supplier<Optional<Secret.Credentials>> read;
    private Optional<Secret.Credentials> pair;   // null until read

    /**
     * @param base {@code RAIL8_GIT_BASE}, whose origin alone is given the credentials
     * @param read the credentials as the store holds them now; called at most once
     */
    BaseCredentials(URI base, Supplier<Optional<Secret.Credentials>> read) {
        this.base = base;
        this.read = read;
    }

    @Override
    public boolean isInteractive() {
        return false;
    }

    @Override
    public boolean supports(CredentialItem... items) {
        for (CredentialItem item : items) {
            if (!(item instanceof CredentialItem.Username || item instanceof CredentialItem.Password)) return false;
        }
        return true;
    }

    @Override
    public synchronized boolean get(URIish uri, CredentialItem... items) {
        if (!GuardedHttps.sameOrigin(base, uri.getScheme(), uri.getHost(), uri.getPort())) return false;
        if (pair == null) pair = read.get();
        if (pair.isEmpty()) return false;
        for (CredentialItem item : items) {
            if (item instanceof CredentialItem.Username user) user.setValue(pair.get().user());
            else if (item instanceof CredentialItem.Password password) password.setValue(pair.get().password().toCharArray());
            else return false;
        }
        return true;
    }
}
