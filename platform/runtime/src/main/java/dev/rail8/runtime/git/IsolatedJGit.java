package dev.rail8.runtime.git;

import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.SystemReader;

/**
 * JGit set up for the whole process, once: it reads no git configuration of the machine ({@code /etc/gitconfig}), of a user
 * ({@code ~/.gitconfig}, {@code ~/.config/git/config}) or of JGit's own ({@code ~/.config/jgit/config}), and writes none. Finding the
 * machine's configuration is what makes JGit start {@code git} as a child process, so with this in place it starts none. Only a
 * repository's own {@code config} is read. The setting holds for every user of JGit in the process.
 */
final class IsolatedJGit {

    private static boolean installed;

    private IsolatedJGit() {}

    /** Puts the setting in place on the first call; every later call does nothing. */
    static synchronized void install() {
        if (installed) return;
        SystemReader.setInstance(new NoConfiguration(SystemReader.getInstance()));
        installed = true;
    }

    /** The JVM's own reader, with an empty configuration in place of every file outside a repository. */
    private static final class NoConfiguration extends SystemReader.Delegate {

        NoConfiguration(SystemReader delegate) {
            super(delegate);
        }

        @Override
        public FileBasedConfig openSystemConfig(Config parent, FS fs) {
            return new Empty(parent, fs);
        }

        @Override
        public FileBasedConfig openUserConfig(Config parent, FS fs) {
            return new Empty(parent, fs);
        }

        @Override
        public FileBasedConfig openJGitConfig(Config parent, FS fs) {
            return new Empty(parent, fs);
        }
    }

    /** A configuration with no file: it loads nothing, saves nothing and never changes. */
    private static final class Empty extends FileBasedConfig {

        Empty(Config parent, FS fs) {
            super(parent, null, fs);
        }

        @Override
        public void load() {
            // no file to read
        }

        @Override
        public void save() {
            // no file to write: what JGit would keep here is kept in memory for the process
        }

        @Override
        public boolean isOutdated() {
            return false;
        }

        @Override
        public String toString() {
            return "no configuration file";
        }
    }
}
