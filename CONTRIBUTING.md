# Contributing to LowTalk

Thanks for wanting to help. A few things to know before your first pull
request.

## The agreement

LowTalk is MIT licensed, and it is important that it stays easy to relicense
or transfer as a whole in future. So every contributor accepts the short
[Contributor License Agreement](CLA.md) once, by adding this line to their
first pull request:

    I have read the CLA in CLA.md and I agree to its terms.

Pull requests without it can't be merged, however good they are.

## No copied server code

We learn the Hytale API by reading it, and that's fine. Copying decompiled
server code into this repository is not. Write your own implementation
against the public API. If a piece of behaviour can only be achieved by
copying, open an issue and we'll find another way or ask Hypixel.

## Code layout

- `parser/`, `model/`, and `runtime/` must not import anything from
  `com.hypixel`. They are tested with plain JUnit and must stay that way.
- Everything that touches the server lives under `hytale/`.
- Public extension points live under `api/`. Changing them is a breaking
  change and needs a note in the changelog.

## Style

Follow the conventions Hypixel uses in their own plugins where they exist:
codec-defined config, ECS systems for entity hooks, custom UI pages for
windows, `HytaleLogger` for logging. The aim is that LowTalk reads like it
belongs next to the built-in plugins. The conventions we have confirmed so
far are listed in `docs/DESIGN.md` under "Alignment with Hypixel's
conventions"; add to that list when you learn a new one the hard way.

## Tests and docs

- New syntax needs parser tests and a paragraph in `docs/format.md`.
- New effects or functions need runtime tests with a fake context and a row in
  the tables in `docs/format.md`.
- `./gradlew test` must pass before you open the pull request.

## Working with AI tools

Most of this project was written by an AI coding agent under a person's direction, and contributions made the
same way are welcome. The terms are the same as for any other contribution: you have read and understood what
you are submitting, the tests pass, the CLA line is in the pull request, and nothing is copied from the game's
decompiled sources. Say in the pull request if a tool did most of the typing; it helps the reviewer know where to
look.

**Images are the exception.** Generative AI is not used for any image in this mod, and a submission that contains
AI-generated imagery is rejected, whatever the license or the prompt. That covers icons, portraits, textures,
screenshots edited with generative tools, and anything else shown to a player or a reader. Draw it, photograph
it, commission it, or leave it out. Procedurally generated textures are fine when the script that draws them is in
the repository, as the transcript frame is. An image that ships comes with the file it was made in, kept in
[docs/art](docs/art/) beside the export, so anyone can check where it came from. Art may be given under its own
terms rather than the CLA, and an artist keeps their copyright if that is what was agreed; whatever was agreed is
written down in `docs/art/README.md`.

## Reporting bugs

Include the `.talk` file (or a minimal cut-down version), the server log lines
from `[LowTalk|P]`, and the Hytale version.


## Before a release

Boot the built jars on a plain server, not the Gradle dev server. The dev server runs the mod from its source
folders, so it never sees the packaged asset pack; a mistake in packaging (0.2.0 shipped an unparseable example)
reaches users while every dev run passes. Drop `build/dist/LowTalk-<version>.jar` into a scratch server's `mods/`
for each line and wait for "Universe ready!" before tagging.

### The release gate

During development, re-testing is scoped to what changed. A release is not: the whole test tree is walked
again on the final jar, on each line that gets a jar, after the last change that touches the jar. 0.3.0 taught
this one — a game-breaking bug turned up seconds after the tag went on.

1. One clean walk of every check on the final jar, on the release-line server.
2. The same walk on the pre-release line when a pre-release jar ships. A jar that goes out is a jar that was
   walked.
3. Every result stamped with that jar's build id. A pass carried over from an earlier build does not count. A
   fault found during the walk means a fix, a new jar, and a new walk. **The id covers the code, not the
   version string** — it is a hash of the jar's entries with the manifest's version blanked, so bumping the
   version does not invalidate a walk, while changed code, a changed server-version range, a changed
   dependency or a changed shipped asset all do. That distinction was learned the expensive way: 0.4.0 to
   0.5.0 once discounted fifty-six results against a jar that differed in one entry and one line of it.
4. Nothing reported left hanging: every complaint is fixed, failed with a reason, or written down as a known
   gap.
5. Every known gap written down, with why nothing covers it.
6. The built jars booted on a plain server, as above.
7. The documentation pass comes after the walk, and then the jars are rebuilt to confirm the build id has not
   moved. Same id, same jar, so the walk still describes what ships. A moved id means something outside the
   docs changed and the walk is stale — but say *what* moved before accepting that, because the id is evidence
   and not a verdict. Comparing the two jars entry by entry takes a minute and answers it: if the only entry
   that differs is `manifest.json` and the only line in it is the version, the walk stands and the release
   notes should say so with the CRCs rather than assert it. The builds are reproducible from a commit, so an
   earlier jar can always be rebuilt to make that comparison.

The walk itself is driven by a separate harness mod,
[LowTalkHarness](https://github.com/chromecide/LowTalkHarness), so the LowTalk being tested is the jar that
ships rather than a build with test code in it. Its `records/` folder holds what was actually tried, per check,
per server version, stamped with the build id it was observed on; its `docs/protocol.md` is the session
protocol these seven rules come from. 0.4.0 was walked this way on Hytale 0.6.8 and on 0.7.0-pre.3.1.

**A release is gated on the walk, and the walk is done by hand by a maintainer.** Not because a contributor
could not do it — the harness is public and its protocol is written down precisely so the walk is reproducible
by someone else — but because the claim on the listing is that every release was played before it shipped, and
somebody has to have actually played it. So a change can be reviewed and merged by anyone; cutting a release
means somebody sat down and walked the tree. There is currently one maintainer.

## Branches, tags and Hytale patchlines

Hytale has a release line and a pre-release line, and the pre-release becomes the next release. A mod jar carries
a server-version range in its manifest, so we owe one jar per line.

- **`main` is the only branch.** One source tree builds for both lines, and that constraint is deliberate:
  where an API moved, prefer a helper that exists on both lines over a version-specific call, and put the
  awkward cases behind a small compatibility class (see `hytale/compat/`) rather than behind a branch. Prefer
  the game's own helpers over building packets or reaching into internals, because the helpers are what stay
  stable. There was a `prerelease` branch until 0.4.0; it is gone, because it drifted five commits behind
  through a whole release and anything built from it would have shipped stale code while looking current.
- **Versions** are the mod's own (`version` in gradle.properties, semantic). `./gradlew build` makes the
  release-line jar; `./gradlew buildAll` makes both, from the same commit, into `build/dist/`. The pre-release
  jar is produced by `buildPreRelease`, which re-invokes the build with the `prerelease_*` properties and adds
  the game version as build metadata (`0.4.0+hytale.0.7.0-pre.3.1`). Both jars in a release come from the one
  tagged commit.
- **A separate run directory per line**, so pre-release worlds never touch release worlds. These are plain
  scratch servers, not worktrees: drop the built jar in `mods/` and boot it.
- **Tags** `vX.Y.Z` mark releases on `main`. A GitHub release carries both jars and states the Hytale versions.
- **CurseForge carries the release-line jar only; a pre-release jar is published by us on GitHub and nowhere
  else.** This is settled policy rather than a per-release decision, and the reason is not ours: Hytale's
  in-game Mod Browser picks the wrong file when one listing offers two jars with different manifest
  `ServerVersion` ranges. Publishing both for 0.4.0 handed a client on the release channel the pre-release jar,
  which its server then refused. Neither the game-version tag nor the Main File designation steered it. The
  symptom is worse than a refusal would be: the mod installs, the client quietly declines to enable it, and the
  only trace is one line in the client log — so the person who installed it has nothing to go on. Removing the
  pre-release file fixed it immediately. Keeping the listing to one jar is therefore the rule, not a workaround
  to be revisited each time a new pre-release line opens. It costs the pre-release line a storefront and buys
  every CurseForge installer the file they asked for. The bug is theirs and is still unreported; if it is fixed,
  this is worth revisiting, and until then do not re-litigate it per release.

### Every pre-release is tracked; not every pre-release gets a jar

These are two different jobs, and keeping them apart is what makes it affordable to follow a line that moves
weekly.

**Tracking** happens as soon as Hytale publishes a build, and it is mostly mechanical. Steps 1 and 2 use two
scripts in [`tools/`](tools/); what they do is described here too, so the process does not depend on them.

1. **Notice the build exists** — [`tools/hytale-check-versions.sh`](tools/hytale-check-versions.sh) asks
   Hytale's Maven repository (`maven.hytale.com/<channel>/com/hypixel/hytale/Server/maven-metadata.xml`)
   rather than the launcher, so you learn about a new version while the build you have is still on disk.
2. **Archive the build you have, before letting the launcher update** —
   [`tools/hytale-archive.sh`](tools/hytale-archive.sh) copies the server jar and its assets out of the
   launcher install. The launcher replaces that install in place, so an un-archived version is simply gone,
   and an API diff against the previous version is the only way to tell a quiet patch from a breaking one.
3. Decompile the new jar, diff the classes, and run the harness's `whatChanged <oldArchive> <newArchive>` to
   name the checks worth re-running.
4. Build both jars and boot them. Fix whatever broke, on `main`, so one tree still builds for both lines.
5. Write what you found in the changelog under a `Hytale <version> notes` heading: what broke, what was
   deprecated, what held. A replacement API that compiles can still behave differently, so say which of the two
   you actually established.

That last step is the point of tracking. "It compiles and boots on the new pre-release, and nothing has been
walked on it" is a useful, honest, publishable state — and writing it down is what stops "we follow the
pre-release line" being a claim with nothing behind it.

**Shipping a pre-release jar** is the other job, and it needs the full release gate above: a clean walk of the
whole tree on that line, on the final jar. A jar that goes out is a jar that was walked. So a tracked
pre-release may sit for weeks with no jar published, and that is working as intended rather than a backlog.
