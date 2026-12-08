package dev.rail8.runtime.git;

import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.FS_POSIX;
import org.eclipse.jgit.util.SystemReader;

/**
 * JGit set up for the whole process, once: it reads no git configuration of the machine ({@code /etc/gitconfig}), of a user
 * ({@code ~/.gitconfig}, {@code ~/.config/git/config}) or of JGit's own ({@code ~/.config/jgit/config}), and writes none. Finding the
 * machine's configuration is what makes JGit start {@code git} as a child process. The other process JGit starts asks a shell for
 * the umask, the first time it sets a file executable, which it does when it makes a repository; in its place the umask is
 * {@link #UMASK}: a file JGit makes executable is executable by its owner only. With both in place JGit starts no process. Only a
 * repository's own {@code config} is read. The setting holds for every user of JGit in the process.
 */
final class IsolatedJGit {

    /** The umask JGit applies when it sets a file executable: nothing for the group and for others. */
    static final int UMASK = 0077;

    private static boolean installed;

    private IsolatedJGit() {}

    /** Puts the setting in place on the first call; every later call does nothing. */
    static synchronized void install() {
        if (installed) return;
        SystemReader.setInstance(new NoConfiguration(SystemReader.getInstance()));
        if (FS.DETECTED instanceof FS_POSIX posix) posix.setUmask(UMASK);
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
