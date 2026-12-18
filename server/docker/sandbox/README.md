# extender-sandbox (Linux)

Unprivileged launcher that confines every subprocess the Extender server starts inside a
builder container (the macOS standalone builders use the Seatbelt launcher in
[`server/scripts/standalone/sandbox/`](../../scripts/standalone/sandbox/README.md) instead) (compilers, linkers, `emcc`, Gradle, `dotnet`, R8, the manifest merge tool,
wine). The server wraps each command as

```
extender-sandbox --job /tmp/job123 --ro /usr --ro /opt ... --rw /tmp/job123 ... --net none --strict -- clang++ ...
```

and treats the launcher like the command itself: same stdin/stdout/stderr, same working
directory, exit code passed through (128+signal when the command died from a signal).

## What it enforces

| Layer | Mechanism | Effect |
|---|---|---|
| Filesystem | Landlock (kernel >= 5.13) | Only `--ro` (read + execute), `--rw` (read/write, no execute, no device nodes) and `--rwx` paths exist for the command; everything else is `EACCES`. A `--rw`/`--rwx` path inside `--job` is refused (exit 127) when the descriptor it opens resolves outside that directory: the job can replace anything in it with a link. Landlock also denies ptrace and `/proc/<pid>/fd` access to processes outside the sandbox. On kernel >= 6.7 TCP bind/connect is denied at the LSM level too; on >= 6.12 the command cannot signal processes outside the sandbox or reach their abstract unix sockets. |
| Network | seccomp BPF | With `--net none`, `socket()` fails with `EAFNOSUPPORT` for every family except `AF_UNIX` (needed by wineserver, MSBuild, Python multiprocessing). `--net all` lifts only this rule. `connect()` itself is not filtered: an AF_UNIX socket, once created, can still reach any *filesystem-path* socket the command has ordinary Unix permission to reach - see the operator note below. |
| Dangerous syscalls | seccomp BPF | `ptrace`, `process_vm_*`, `mount`/`umount`, `unshare`, `setns`, `pivot_root`, `chroot`, keyring, `bpf`, `perf_event_open`, `userfaultfd`, `io_uring_setup`, module and kexec calls return `EPERM`. The filter covers x86_64, aarch64 (Rosetta, arm64 images) and i386 (wine's 32-bit helpers); other ABIs get `EPERM`, never `SIGKILL`. |
| Resources | rlimits | `--cpu` (RLIMIT_CPU), `--nproc`, `--fsize`, `--nofile`; `0` or absent = unlimited. |
| Lifecycle | subreaper parent | The parent stays outside the sandbox. It kills the command's whole process tree when the command exits or when it receives SIGTERM/SIGINT/SIGHUP, including daemonised escapees that got reparented to it. Everything below it is stopped with SIGSTOP, sweep after sweep until nothing is left running, before the SIGKILL, so a chain that forks and exits cannot stay ahead of the teardown. |

`--strict` makes a missing Landlock or seccomp a hard failure (exit 127); without it the
launcher degrades silently, which is what the server does in non-strict mode after logging the
`--probe` result once at startup.

`--probe` prints `landlock_abi=<n> seccomp=<yes|no> session=yes` (`landlock_abi=0` = unavailable;
the server's strict mode needs ABI 3+, where `truncate(2)` is mediated; `session=yes` is how the
server knows the launcher has `--session`).
`--check-sockets` reports which socket families can be created, for self-tests.

## Job sessions

A Landlock domain is made by one process and inherited by its children, so two launcher runs
with the same grants are still two sandboxes. That is wrong for a toolchain that keeps a helper
between commands: wine starts one `wineserver` per prefix, the server opens files for every
wine process and signals them, and it belongs to whichever command started it first. With one
launcher per command the server dies with that command, serves the others under its grants,
and from ABI 6 cannot signal them at all.

```
extender-sandbox --session --job /tmp/job123 --ro /usr ... --rw /tmp/job123 ... --net none --strict
```

confines a whole job instead. The confined child does not exec; it stays as a supervisor and
starts every command of the job as its own child, in the one domain. The server talks to it in
frames over stdin and stdout (the launcher's stderr stays free for its own messages):

| Direction | Frame | Payload |
|---|---|---|
| to the supervisor | `S` spawn | limits (cpu, nproc, fsize, nofile), working directory, argv, environment |
| | `K` kill | none: SIGKILL to the command's process group |
| from the supervisor | `R` ready | Landlock ABI; once, when the sandbox is in place |
| | `O` output | bytes the command wrote to stdout or stderr |
| | `X` exit | exit code, or 128 + signal |

Every frame is a 4-byte length, a type byte, a 4-byte command id and the payload, big endian;
`extender-sandbox.c` has the exact layout. Closing stdin ends the session.

What differs from one launcher per command:

* A command is over when its own process exits, not when its output pipe closes: the
  wineserver it started holds that pipe for the rest of the job. Its output is what the pipe
  holds at that moment; what is written there later is not the command's.
* Nothing is killed when a command exits. A kill request reaches the command's process group
  only; the freeze-and-kill sweep over everything the job started runs once, when the session
  ends (stdin closed, the supervisor died, or the launcher got SIGTERM).
* A finished command's output pipe is not closed while something still holds it: it is
  drained to nowhere, so a wineserver writing to the stdout it inherited does not get `EPIPE`. Each such pipe is a
  descriptor of the supervisor; a job that uses them up cannot start its next command.
* Limits come with each command. What a command leaves running keeps that command's limits:
  the wineserver has those of the first wine command of the job, so a CPU limit ends it in the
  middle of a long build. Wine clients do not notice their server dying and wait until the
  command timeout. Grants and the network mode are fixed for the session: the server starts a
  new one when a command needs different grants, and also when a path the command is granted
  was made, or removed and made again, after the session started. A rule is for the file or
  directory the launcher found at the name, not for the name. The server compares what the
  name gave before the session started with what it gives now; a build that changes a name
  while a launcher starts and changes it back is not seen, and its commands then lack the
  grant, as a command with a launcher of its own does when the name changes after its start.
* The supervisor runs beside the build, with its uid and in its domain. It is non-dumpable, so
  the commands cannot open its frame streams through `/proc`, but they can kill it; that ends
  their own job. The server treats what it sends as untrusted input. When a command or a
  request is past its timeout and the supervisor does not answer, the server ends the session
  with a signal to the launcher: SIGTERM, and SIGKILL five seconds later.

The server uses sessions when `extender.sandbox.job-session` is set
(`EXTENDER_SANDBOX_JOBSESSION`). A build then has up to two at a time: one for its toolchain
commands and one, with network access and the cache grants, for its dependency resolvers.

What a toolchain needs from a session is the image's business, not the server's. The image
says it with three more settings, all optional:

| Setting | Image variable | Meaning |
|---|---|---|
| `job-session-env` | `EXTENDER_SANDBOX_JOBSESSIONENV` | `NAME=value,...` for every command of a session, set after the job's own environment. `{session}` in a value is the session's directory, `<job>/session` or `<job>/session-resolver`. |
| `job-session-setup` | `EXTENDER_SANDBOX_JOBSESSIONSETUP` | Command line run in a session before the first command of a job, confined like any other and with the same environment, limits and timeout. The job fails when it does. It runs once for each kind of session, also when the session is opened again for wider grants. |
| `job-session-cleanup` | `EXTENDER_SANDBOX_JOBSESSIONCLEANUP` | Command line run when the job is over and its sessions have ended, once for each kind that was set up: in a sandbox of its own, without network, with the session's environment. For what the session left outside the job directory. A failure is logged. |

The session directories are in the job directory, so the build can replace them. The server
refuses a link it finds at a session directory's name when it starts a command, but a build
that is running can put one there afterwards, also while the setup runs. The setup and the
commands after it then act through that link with the grants of their session, and the
resolver session can write where the toolchain session cannot. This is not closed. A setup
command should refuse a link that is there when it starts and a cleanup command should do
nothing when it finds one, as the wine script does. The server runs no command in a session
whose setup failed, so what a failed setup made in part is never used.

The wine images use all three (`Dockerfile.wine-env`, `wine/job-session.sh`). Every session
gets a wine prefix of its own, `{session}/wineprefix`, made from the image's, which is granted
read-only (`EXTENDER_SANDBOX_IMAGEREADONLYPATHS`). The prefix is what a wineserver is keyed by,
so a shared one would put every job, and both sessions of a job (`dotnet publish` runs
`wine lib.exe` on the Windows images), on whichever server came first. The registry and
`drive_c/users` are copied and the rest of `drive_c` is linked to the image's prefix; `setup
--copy` copies all of it. A template without a `drive_c` directory of its own with something
in it is refused, and so is one with an entry of `drive_c` that cannot be read: wine would
make the missing part from scratch. The cleanup removes the server's directory under
`/tmp/.wine-<uid>`.

## Why not bubblewrap / nsjail / firejail

Docker's default seccomp profile allows the Landlock and seccomp syscalls unconditionally but
requires `CAP_SYS_ADMIN` for `clone` with namespace flags, `unshare`, `setns` and `mount`.
Namespace-based sandboxes therefore cannot run inside the builders without weakening the
container boundary, while this launcher needs no capabilities at all.

## Building

The file has no dependencies beyond a C compiler and libc; it is compiled statically in the
build stage of `Dockerfile.base-env` and installed as `/usr/local/bin/extender-sandbox`.
Landlock/seccomp constants are declared locally so the headers of the build image do not
matter; the ABI is detected at run time and unsupported rights are masked.

```
gcc -O2 -Wall -Wextra -static -o extender-sandbox extender-sandbox.c
```

## Testing

`selftest.sh` runs the launcher through the checks that matter (granted vs unlisted paths,
writes, exec from a writable directory, socket families, exit codes, tree cleanup, SIGTERM,
RLIMIT_FSIZE, and sessions through `session-client`, a small frame client built beside the
launcher for this). It needs a Linux kernel with Landlock, e.g.

```
docker run --rm <extender-base-env image> sh /usr/local/share/extender-sandbox/selftest.sh
```

It must run natively: under Rosetta (a `linux/amd64` image on an Apple Silicon Docker Desktop)
`--probe` reports `landlock_abi=0 seccomp=no` because Rosetta does not pass those syscalls
through, and the self-test exits 2. Use the arm64 build of the image there, or a Linux host.

## Notes for operators
* A Landlock rule on a single file is accepted by the kernel but grants nothing on 9p mounts,
  which is what Docker Desktop on Windows uses for bind mounts (`/app`, `/etc/extender/apps`);
  directory rules on the same mount work. Tools named by `read-only-env-variables` that point
  at a file (`MANIFEST_MERGE_TOOL`) are therefore granted through their directory, and the
  launcher warns `landlock rule for <file> was accepted but does not grant access` when a
  file rule it was given turns out to be dead. ext4/overlay-backed hosts and CI are unaffected.


* Landlock is an allowlist with no deny rules: never mount a secret under a granted path.
  The server grants an enumerated `/etc` subset for that reason (`/etc/extender/credentials`
  and `/etc/defold/users` are not granted).
* Paths that do not exist are skipped silently, so one list can serve every image.
* Without a job session, wineserver runs inside the sandbox of the wine command that started
  it and is killed with it, and every job shares one `WINEPREFIX`: a concurrent wine command
  connects to that same wineserver, is served under the first command's grants, and loses it
  when that command ends. Job sessions (above) give each job its own server in its own
  sandbox. A persistent wineserver outside the sandbox is no answer: it would open files on
  behalf of sandboxed clients. The wine images therefore grant their prefix read-only: with
  the sandbox on and job sessions off, wine has no prefix it can write.
* Open issue, with job sessions too: a job's wineserver listens on a socket under
  `/tmp/.wine-<uid>`, which every job can write to and, as the next note explains, connect
  into. A build that goes looking can reach the wineserver of a job running beside it in the
  same container and have it open that job's files. Closing this needs one wine job per
  container at a time, a uid per job, or Landlock ABI 9 (`LANDLOCK_ACCESS_FS_RESOLVE_UNIX`),
  which denies connecting to a socket of another domain.
* A 32-bit process cannot create even an AF_UNIX socket with `--net none`: i386 goes through
  `socketcall()`, whose socket family is in user memory where seccomp cannot read it, so the
  call is refused whole. Wine's default loader is 32-bit and then fails to reach its
  wineserver (`wine: socket : Address family not supported by protocol`); the wine images set
  `WINEARCH=wow64`, which keeps all of wine's Unix processes 64-bit.
* `--net none` denies creating any socket except AF_UNIX (wineserver, MSBuild, Python
  multiprocessing all need it), but neither Landlock nor seccomp restrict what an AF_UNIX
  socket can then `connect()` to. Landlock's unix-socket scoping (ABI >= 6) covers only the
  *abstract* namespace; a socket bound to a filesystem path is unrestricted at every ABI this
  launcher supports, and seccomp cannot inspect `connect()`'s target (the address is a pointer
  into the command's own memory, which a BPF filter cannot dereference). So a command can reach
  any filesystem-path AF_UNIX socket it has ordinary Unix DAC permission to read, independent of
  `--net none` and of any `--ro`/`--rw`/`--rwx` grant. This is not something the launcher can
  close on its own: never mount a host socket (`docker.sock`, an SSH/GPG agent's socket, a
  desktop session's `XDG_RUNTIME_DIR`) into a builder container or its job directories. The
  server additionally strips the well-known variables that would tell a build where to find one
  (`env-deny-patterns` in `application.yml`), but that only stops a build from being *told* -
  one that already knows or guesses a well-known path is not stopped by it.
