"""Run the repository's Maven wrapper on a Linux filesystem using a local Docker Engine."""
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile


ROOT = Path(__file__).resolve().parents[1]
DOCKERFILE = ROOT / "ci" / "maven-docker.Dockerfile"


def snapshot(repo, temporary):
    """Archive working bytes with Git's modes and checkout rules, leaving the real index and objects alone."""
    def git(*args, **kwargs):
        return subprocess.check_output(["git", *args], cwd=repo, **kwargs)

    objects = temporary / "objects"
    objects.mkdir()
    original = git("rev-parse", "--path-format=absolute", "--git-path", "objects").decode().strip()
    env = dict(os.environ, GIT_INDEX_FILE=str(temporary / "index"), GIT_OBJECT_DIRECTORY=str(objects),
               GIT_ALTERNATE_OBJECT_DIRECTORIES=original)
    git("update-index", "-z", "--index-info", env=env, input=git("ls-files", "--stage", "-z"))
    git("-c", "core.filemode=false", "add", "-A", "--", ".", env=env)
    tree = git("write-tree", env=env).decode().strip()
    archive = temporary / "source.tar"
    git("archive", "--format=tar", f"--output={archive}", tree, env=env)
    return archive


BUILD = r"""
set -eu
mkdir /tmp/reports
tar -xf /tmp/source.tar
git init -q -b build
git add -f -A -- .
git -c user.name=Rail8 -c user.email=build@rail8.invalid commit -qm 'Working tree'
cd "$1"
shift
status=0
/work/mvnw "$@" || status=$?
cd /work
find . -type d \( -path '*/target/surefire-reports' -o -path '*/target/failsafe-reports' -o -path '*/target/site/jacoco*' \) \
    -prune -exec cp -r --parents -t /tmp/reports -- {} + -o -type f -path '*/target/jacoco*.exec' \
    -exec cp --parents -t /tmp/reports -- {} +
exit "$status"
"""


def container_access(socket_group):
    """A Testcontainers run uses the local Desktop engine to start its sibling database containers."""
    if socket_group is None:
        return []
    return [f"--group-add={socket_group}", "--env=TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal",
            "--mount=type=bind,source=/var/run/docker.sock,target=/var/run/docker.sock"]


def main(args):
    dockerfile = DOCKERFILE.read_bytes()
    image = "rail8-maven:" + hashlib.sha256(dockerfile).hexdigest()[:16]
    subprocess.run(["docker", "build", "--tag", image, "-"], input=dockerfile, check=True)
    access = []
    if args[:1] == ["--testcontainers"]:
        args = args[1:]
        group = subprocess.check_output(["docker", "run", "--rm", "--network=none", "--cap-drop=ALL",
            "--security-opt=no-new-privileges", "--mount=type=bind,source=/var/run/docker.sock,target=/socket,readonly",
            "--entrypoint=stat", image, "-c", "%g", "/socket"], text=True)
        access = container_access(int(group.strip()))
    cwd = Path.cwd()
    relative = cwd.relative_to(ROOT).as_posix() if cwd.is_relative_to(ROOT) else "."
    reports = ROOT / "target" / "docker-maven"
    reports.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="rail8-maven-") as directory:
        archive = snapshot(ROOT, Path(directory))
        container = subprocess.check_output([
            "docker", "create", "--init", "--cpus=4", "--memory=8g", "--cap-drop=ALL",
            *access,
            "--security-opt=no-new-privileges", "--mount=type=volume,source=rail8-maven-cache,target=/home/ubuntu/.m2",
            "--entrypoint=bash", image, "-c", BUILD, "build", relative, *(args or ["verify"])
        ], text=True).strip()
        try:
            subprocess.run(["docker", "cp", str(archive), f"{container}:/tmp/source.tar"], check=True)
            started = subprocess.run(["docker", "start", "--attach", container])
            status = int(subprocess.check_output(["docker", "inspect", "-f", "{{.State.ExitCode}}", container], text=True))
            destination = reports / container[:12]
            destination.mkdir()
            copied = subprocess.run(["docker", "cp", f"{container}:/tmp/reports/.", str(destination)])
            if copied.returncode == 0:
                print(f"Maven reports: {destination}", flush=True)
            return status or started.returncode or copied.returncode
        finally:
            subprocess.run(["docker", "rm", "--force", "--volumes", container], stdout=subprocess.DEVNULL)


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv[1:]))
    except subprocess.CalledProcessError as error:
        sys.exit(error.returncode)
