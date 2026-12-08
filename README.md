# qits-agents-daemon

The process inside a project's **long-running agent** container (qits-2519), published as the
`qits/agent` image. One container holds one agent (`developer` of project `qits`, say). The daemon:

- puts the project's wrapper checkout on the kept work volume and keeps it on every commit the
  platform takes;
- pushes the agent's branches for it;
- keeps one Claude session alive, fed with the agent's turns and reported back.

It talks to qits-agents-service **only through its REST doors** (qits-2518), with the agent's own
token. There is no socket and no frame codec.

## Modules

| Module | Artifact | Holds |
| --- | --- | --- |
| `agents-daemon-protocol` | `eu.wohlben.qits:qits-agents-daemon-protocol` | `AgentImage.VERSION`, filtered from the release version. qits-agents-service pins this jar; its version is the `qits/agent` tag. |
| `agents-daemon` | `eu.wohlben.qits:qits-agents-daemon` | The Quarkus command-mode app (native in the image). |

`docker/Dockerfile` builds the image on `qits/workspace-base` (git, JDK, node, claude, the qits CLI,
`qits-browser-mcp`, `/usr/local/bin/qits-git-credential`).

## Environment

What `AgentSpecs` in qits-agents-service gives the container. The project id is read from `launch`.

| Name | Value |
| --- | --- |
| `QITS_AGENTS_DAEMON_PROJECT` | project slug, `qits` |
| `QITS_AGENTS_DAEMON_AGENT_NAME` | e.g. `developer` |
| `QITS_AGENTS_DAEMON_WRAPPER` | the wrapper repository, `qits-qits` |
| `QITS_AGENTS_DAEMON_GIT_BASE` | `https://githost.qits.<domain>/git/<projectSlug>` |
| `QITS_AGENTS_DAEMON_SERVICE_URL` | `https://agents.qits.<domain>/agents` |
| `QITS_TOKEN` | the agent's own commissioned token |
| `QITS_DOMAIN` | the platform domain |
| `GIT_CONFIG_GLOBAL=/etc/qits-gitconfig`, `QITS_GIT_AUTH_*` | so git authenticates with `QITS_TOKEN` |

Optional, derived from `QITS_DOMAIN` when unset: `QITS_AGENTS_DAEMON_EVENTS_URL`
(`https://events.qits.<domain>`), `QITS_AGENTS_DAEMON_GITHOST_URL`
(`https://githost.qits.<domain>`), `QITS_PLATFORM_MCP_URL` (`https://mcp.qits.<domain>/mcp`).
`QITS_AGENTS_DAEMON_WORKSPACE` (`/workspace`) and `QITS_AGENTS_DAEMON_CLAUDE_MOUNT` (`/claude-home`)
exist for tests and hand runs. `QITS_AGENTS_MIGRATION_BUNDLE_MAX_BYTES` (16777216, qits-agents-service's
own 16 MiB cap) bounds a migration bundle that carries the session's transcript (see Migration). A container missing a required name logs `Not starting: the
container's environment lacks [...]` and idles.

## Behaviour

**Provisioner.** If `/workspace/<wrapper>/.git` is absent: `git clone <gitBase>/<wrapper>`, every
submodule url rewritten to its sibling `<gitBase>/<name>` and initialised, then each submodule
`git switch -q main` and `git merge --ff-only origin/main`. The volume is kept across restarts, so
later starts only catch up. A failed clone is retried every 30 s.

**MainFollower.** On `SCMPublishCommit` of this project for repository `R` (the wrapper or one of its
submodules; `repoId` is resolved through the githost's `GET /githost/api/repository-records/{id}` when the event has no
`repoName`): `git fetch --prune origin` in `R`, and on `main` a `git merge --ff-only origin/main`. A
wrapper move materialises newly declared submodules only — existing ones follow their own `main`,
never the gitlink. A 60 s backstop fetches and fast-forwards everything. It moves only a repository
on `main` with no tracked changes (`git status --porcelain --untracked-files=no`, plus
`--ignore-submodules=all` for the wrapper); anything else is skipped and named on the next report.
It never resets, stashes, cleans or forces.

**OriginPush.** Every 10 s, in the wrapper, every submodule and every repository a worktree of
theirs holds: each local branch other than `main` whose tip origin lacks is pushed, `git push
origin <branch>:<branch>`, never `--force`. A refusal is not retried until the branch tip changes.
Detached HEADs are never pushed.

**AgentKeeper.** One interactive, `REPOSITORY`-scoped session of surface `project.agent` in
`/workspace/<wrapper>`, with MCP `qits` (the agent's bearer) and `browser`, the launch's model and
effort, and an appended system prompt of the overseer brief followed by the launch's `brief`. Each
of the launch's `disabledPlugins` (the roster declaration's, qits-2967) is `false` in the
session's `enabledPlugins`, inside its one `--settings`, so this agent runs without those Claude
Code plugins while every other agent keeps the shared volume's set.

- `launch` is read at start, every 30 s and on every `ProjectAgentChanged` for this agent.
- **The session is what a memory shortage kills (qits-3205).** Every process in the container
  starts at the container's `oom_score_adj` (800), the daemon and docker-init included. Right after
  each launch `SessionOomScore` reads the session's pid from the harness library's pid file
  (`/tmp/qits-cmd-<command>.pid`, written by the session's shell before it execs `claude`; awaited
  up to 5 s) and writes `1000` to its `/proc/<pid>/oom_score_adj`, then to each process the session
  has already started, top-down; everything it starts later inherits 1000. Raising needs no
  privilege. The daemon and its own git children keep 800, so an OOM kill takes the session's
  biggest process (a test run, or at worst `claude`, which is resumed) and the container survives.
  Best effort: a missing pid file or a refused write is a WARN and the launch stands.
- A crash relaunches on a ladder (5 s doubling to 5 min, reset after 10 min up, never giving up),
  resuming `launch.sessionId` (else the last session seen) only when the **session ledger** places
  it at the launch's generation and its transcript is on `/claude-home`. The ledger,
  `/workspace/.qits-agents-daemon/sessions` on the kept work volume, records `<generation>
  <sessionId>` for every session the daemon launched for a generation, so a new container never
  resumes the previous generation's session that `launch.sessionId` may still name.
- A **resumed** session (a crash, an OOM kill, or a new container at the same generation — a spec
  roll) runs in a new harness process, so every subagent of the old one is gone. It begins with the
  **resume notice** (`ResumeNotice`: the subagents are gone; list your work, read each item's thread
  and branches, hand it to a new subagent), typed once before any turn, taken on its
  `UserPromptSubmit`, at most 3 tries. A fresh session never gets it.
- A newer generation ends the session and launches a fresh one; RECOVERY is its first turn.
- Every fresh session past generation 1 begins with its generation's recovery prompt: the pending
  RECOVERY turn of that generation, else the row's `recoveryPrompt` (`GET .../agents/{name}`) when
  the RECOVERY turn was already acknowledged. Typed once per session.
- Turns (read every 10 s and after a launch) are typed one at a time at the session's idle, RECOVERY
  first then by `createdAt`. A typed turn is acknowledged with `delivered` only once the session
  took it (its `UserPromptSubmit` hook, BUSY, for that command) at the running generation; nothing
  else is typed meanwhile, and a session that ends first leaves the turn pending for the next one.
  Not taken within 120 s while the session idles, it is typed again, at most 3 times in all; then it
  is left pending (unacknowledged), the next report's `detail` reads `turn <id> not taken after 3
  tries`, and the later turns go on.
- A **failed turn** — Claude's `StopFailure` hook, an API error ended the turn — leaves the session
  idle but the turn lost. The keeper keeps its own copy of what the session last took (a turn, the
  recovery prompt or the resume notice) and types it again, before anything else, after a backoff of
  1 min doubling to 30 min, for as long as the generation stands; nothing is typed meanwhile. The
  turn was acknowledged when first taken and is never acknowledged again. Reports are IDLE with
  `detail` `turn failed (<n> in a row): <error>` until a turn ends well: a `Stop`, never the
  idle-prompt Notification that follows a failed turn too. A launch forgets the streak.
- Reports: STARTING at launch, IDLE/BUSY from the harness hooks (loopback webhook on 127.0.0.1:13337),
  EXITED or FAILED on exit, always with the running generation and a session id the ledger does not
  place at another generation.
- On container stop the keeper stops first: nothing is typed, acknowledged, reported or launched
  while the sessions are terminated.
- `launch` answering 409 (RETIRED) stops the session; the daemon idles and keeps reading `launch`.

**Migration (qits-3212).** qits-agents-service moves an agent to another execution target: the work
volume is purged and the agent restarts there with an empty `/workspace` and another `/claude-home`.
`launch.migration` (`{id, state, force}`, null or absent when there is no open move) drives the
keeper, on its one thread, once per move id:

- **REQUESTED**: the session is ended the way a stop ends it (a turn in flight included — the
  service refused a BUSY agent unless forced) and no launch happens while the move is REQUESTED,
  PACKED or MOVING, the relaunch ladder included. Then the **leftover check** (`Leftovers`),
  read-only git over every repository `OriginPush` walks plus every nested submodule (`git
  submodule status --recursive`), in every worktree of each: `git --no-optional-locks status
  --porcelain` (`--ignore-submodules=all` for the wrapper) non-empty is `<path>: <n> uncommitted
  paths`; every local branch, `main` included, and a detached HEAD with commits `git rev-list
  --count <tip> --not --remotes=origin` counts is `<path>: branch <name> holds <n> commits no remote
  ref has` (`detached HEAD holds …`). `<path>` is relative to the checkout (the wrapper by its
  directory name; a worktree outside it relative to `/workspace`). A failing git call, or a
  repository of the checkout the walk could not read, is `<path>: could not be checked: <why>` —
  never clean.
  - Findings and not `force`: `PUT .../migration/report` REFUSED with them, and the session is
    launched again, resuming as a restart would. A refusal whose report failed is sent again on the
    next `launch` read; the session is not ended twice.
  - Otherwise the state is packed (`MigrationBundle`), `PUT .../migration/bundle`, then READY with
    the findings (a forced move's) and the session id only when its transcript is in the bundle.
    The session stays ended: the lease ends next and the container is removed. A 413 packs again
    with the memory alone; a failed upload or report is retried on the next `launch` read, and
    READY is never reported without a landed upload unless there was nothing to pack at all.
- **PACKED, MOVING**: hold; nothing is launched.
- **RESTORING** (the new target, after provisioning, before the first launch): `GET
  .../migration/bundle` (404 or empty: nothing to restore; any other failure holds the launch until
  the next read), restored, a carried session recorded in the ledger at `launch.generation` so the
  launch resumes it, then RESTORED; the launch goes on even if that report failed, and it is sent
  again on the next read. A bundle that cannot be restored is a WARN and the agent starts without
  it. A fresh session follows the ordinary rule (the recovery prompt past generation 1).

**The bundle** is a ZIP (`java.util.zip`, deflated; opaque to the service): `manifest.json`
(`{sessionId, generation, cwdSlug}`), `memory/**` (the project's memory directory,
`/claude-home/.claude/projects/<cwdSlug>/memory/`), and `session/<sessionId>.jsonl` plus
`session/<sessionId>/**` (the transcript and its subagent directory) when a session the ledger
places at the launch's generation has its transcript there. `cwdSlug` is the checkout path with
every non-alphanumeric character a `-`, as Claude Code escapes it, and is always computed locally.
Over `QITS_AGENTS_MIGRATION_BUNDLE_MAX_BYTES` it is packed with the memory and manifest alone
(`sessionId` null). Regular files and directories only; unpacking is checked whole first (an
absolute name, `..`, an empty segment, a session id that is no plain name, a link on the way, or
more than 1 GiB unpacked refuses it, writing nothing), then the memory directory is **replaced**,
not merged, and the session files written beside it. Unpacking the same bundle twice is harmless.

**UsageScanner.** Every 60 s, for the running session and every earlier session the ledger places at
the running generation: reads `/claude-home/.claude/projects/*/<sessionId>.jsonl` and its
`<sessionId>/subagents/agent-*.jsonl` from the offset it reached (complete lines only), takes each
assistant `message.id`'s usage once per session (the first line wins; a missing number is 0), and
posts the new messages in batches of at most 500 to `POST .../agents/{name}/usage` with the agent's
bearer. A message whose `cwd` is under `/workspace/worktrees/<qualified id>/` is attributed to that
item. A subagent's lines carry its parent's `cwd`, so a message in `subagents/agent-*.jsonl` is
otherwise attributed to the item its task prompt (the file's first user message) names: the first
`/workspace/worktrees/<qualified id>/` path in it, else the first bare `<project>-<n>`. Anything else
is null (the overseer's own overhead). Offsets live in memory and move only once
the session's batches were accepted: a failed call is retried whole on the next tick, and a new
container rescans from 0; the door's dedupe on `(sessionId, messageId)` absorbs the repeats.

**OverseerBrief.** The platform-owned half of the system prompt: the checkout follows every commit
and is read-only; each item gets worktrees under `/workspace/worktrees/<qualified id>/`; a subagent
does the work; pushes happen automatically; memory is shared, so one heavy test suite runs at a
time and subagents run only the tests they touched; worktrees are removed through the repository
that made them.

**Events.** One SSE connection to `https://events.qits.<domain>/events/api/stream?names=
SCMPublishCommit,ProjectAgentChanged`, reconnecting with backoff (1 s doubling to 30 s), dropped
after 60 s of silence, and followed by a full catch-up (backstop + `launch`) after every connect.
An event is this project's when its `projectId` is the project's id or its slug, both as `launch`
names them (qits-2980): events are moving from the id to the slug (epic qits-2909), and qits-githost
already writes the slug for a push over `/git/<slug>/<repo>`.

**How the daemon ends (qits-3204).** It has no exit of its own: `Main` returns only once the
process was asked to stop (SIGTERM, SIGINT, SIGHUP), and a session that ends — a clean exit 0
included — ends only the session, which the keeper relaunches in place. An orderly stop logs
`qits-agents-daemon stopping: <reason>` first and writes it to the run record,
`/workspace/.qits-agents-daemon/run` (`state`, `pid`, `version`, `started`, `seen`, then `stopped`
and `reason`), whose `seen` heartbeat moves every 15 s. A run that is SIGKILLed — an OOM kill, a
`kill -9` — logs nothing and leaves `state=RUNNING`; the next start reads that, warns with the last
heartbeat, and puts it in its first report's detail. So a container restarted with no shutdown line
in its log was killed, not exited: `docker inspect` on the restarted container need not show that
run's exit code, and `docker events` (`die`, `oom`) holds the real one.

## Log lines

| Line | Meaning |
| --- | --- |
| `INFO MainFollower moved <R> <old7>..<new7> (<event\|timer>)` | `R`'s main moved. The live check reads this. |
| `INFO MainFollower materialised <path>` | a newly declared submodule was cloned onto its main |
| `WARN MainFollower skipped <R>: <paths>` | not moved: tracked changes, off `main`, or diverged (once per cause) |
| `INFO OriginPush pushed <R> <branch> <sha7>` | a branch reached origin |
| `WARN OriginPush refused <R> <branch>: <first line>` | the host said no; retried only on a new tip |
| `INFO AgentKeeper launched <command> at generation <n> (fresh\|resuming <id>)` | a session started |
| `INFO SessionOomScore: session <command> (pid <p>) runs at oom_score_adj 1000, with <n> process(es) it had started` | the launched session is the OOM killer's first choice (qits-3205) |
| `WARN SessionOomScore: session <command> left no pid in <file> within <ms> ms; it keeps the container's oom_score_adj` | the pid file never appeared; the launch stands |
| `WARN SessionOomScore: could not set session <command> (pid <p>) to oom_score_adj 1000: <error>` | the write was refused or the session already ended; the launch stands |
| `INFO AgentKeeper typed <KIND> turn <id> into <command>` | a turn was typed into the session |
| `INFO AgentKeeper typed the generation <n> recovery prompt into <command> (from the agent's row)` | a fresh session's recovery prompt, its RECOVERY turn already acknowledged |
| `INFO AgentKeeper: <command> took the generation <n> recovery prompt` | the session submitted it |
| `INFO AgentKeeper typed the resume notice into <command>` | a resumed session is told its subagents are gone |
| `INFO AgentKeeper: <command> took the resume notice` | the session submitted it |
| `WARN AgentKeeper: a turn of <command> failed (<n> in a row: <error>); typing <what> again in <s> s` | a StopFailure; the backoff runs |
| `INFO AgentKeeper typed <what> into <command> again, after a failed turn` | the backoff ran out |
| `INFO AgentKeeper: <command> ended a turn well after <n> failed ones` | the failure streak ended |
| `INFO AgentKeeper acknowledged <KIND> turn <id>` | `delivered` landed, after the session took the turn |
| `INFO AgentKeeper: <what> typed into <command> was not taken; it stays pending` | the session ended first |
| `WARN AgentKeeper: <what> typed into <command> was not taken within <n> s; typing it again` | no BUSY for it while idle; retyped |
| `WARN AgentKeeper: <what> typed into <command> was not taken after 3 tries; left pending` | given up for this session |
| `INFO AgentKeeper: not resuming <id> at generation <n>: it belongs to <generation m\|no generation this daemon recorded>` | `launch.sessionId` is not this generation's |
| `INFO SessionLedger recorded <id> at generation <n>` | a session placed at its generation |
| `INFO AgentKeeper stopping: no turn is acknowledged from now on` | the container is stopping |
| `INFO AgentKeeper: session <command> exited (exit <n>; relaunching in <s> s): <meaning>` | the session ended (a clean exit 0 included) and is relaunched on the ladder; `<meaning>` reads the code: `it ended by itself, cleanly (...)`, `it ended by itself with an error`, `it was killed by <signal>` |
| `WARN RunRecord: the previous run (pid <p>, <version>, started <t>) ended without an orderly stop; its last heartbeat was at <t>: ...` | the run before this one was SIGKILLed (an OOM kill, most likely) or its container killed; the first report carries it too |
| `INFO RunRecord: the previous run (pid <p>, started <t>) stopped in order at <t>: <reason>` | the run before this one stopped in order |
| `INFO qits-agents-daemon stopping: <reason>` | an orderly stop begins; logged and recorded before anything is torn down |
| `INFO qits-agents-daemon ending: <reason>` | the main thread returns; Quarkus then logs `stopped in` |
| `ERROR Uncaught on thread <name>; the daemon goes on` | a throwable no thread caught |
| `INFO AgentKeeper: the agent is retired (...)` | `launch` answered 409 |
| `INFO AgentKeeper: ending session <command> for move <id> (<state>)` | a move holds the session (qits-3212) |
| `WARN AgentKeeper refused move <id>: <n> finding(s): <findings>` | leftover work; REFUSED is reported and the session resumes |
| `INFO AgentKeeper packed move <id> (<n> bytes\|nothing to carry)[, carrying session <s>]; the session stays ended` | uploaded and READY reported |
| `WARN AgentKeeper: move <id> not packed yet (<why>); tried again on the next launch read` | packing, upload or READY failed |
| `INFO AgentKeeper restored move <id>, carrying session <s>\|no session carried` | the bundle was restored on the new target |
| `INFO AgentKeeper: move <id> holds no bundle; nothing to restore` | `GET .../migration/bundle` answered 404 |
| `INFO EventFollower connected to <url>` | the event stream is up |
| `WARN UsageScanner: reporting usage failed (<why>); retrying every 60 s` | the usage door refused or was unreachable; once per streak |
| `INFO UsageScanner: the usage door accepts reports again` | the streak ended |

## Contracts

Consumer pacts, flat in `pacts/`: `qits-agents-daemon_qits-agents-service.json` (the four doors, in
the provider state `a running agent calling as itself`, `getAgent` in `a running agent`, and the
move's doors of qits-3212 — `getAgentLaunch`, `putAgentMigrationBundle` and `reportAgentMigration`
READY in `a running agent with a requested migration calling as itself`, `getAgentMigrationBundle`
and `reportAgentMigration` RESTORED in `a running agent with a restoring migration calling as
itself`) and
`qits-agents-daemon_qits-githost-goservice.json` (`getRepositoryRecord`, in the state `a project
with repository rows`). The daemon serves no HTTP and
records no golden masters.
