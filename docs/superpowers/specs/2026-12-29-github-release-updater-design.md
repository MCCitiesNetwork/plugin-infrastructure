# GitHub release updater: design

Status: approved 2026-12-29. Integrity is SHA-256 only; signed releases were considered and left out.

Items marked **(call)** were proposed by the author and approved with the design.

## Why

Updating Realty and player-notifications means downloading jars and copying them into place by hand:
the plugin jar, then each module jar. This adds a reusable updater to plugin-infrastructure that does
the checking, downloading and placing. Each server chooses how much of it is automatic.

## Goals

- Find new releases of a plugin on its public GitHub repository.
- Update the plugin jar and its installed module jars together, with one restart.
- Let the server's config choose between nothing, notification, and automatic download.
- Never leave a server unable to start because GitHub is down or a download was cut short.

## Non-goals

- Private repositories and GitHub tokens. Keystone is out of scope for now.
- Restarting the server, or swapping code while it runs.
- Installing modules that are not already installed.
- Updating a module on its own. Plugin and modules are released together under one version.
- Repairing a hand-made mix, such as an old module beside an up-to-date plugin.
- Rolling back. Older jars stay on GitHub.
- Checking versions of *other* plugins. For example, Realty's `player-notifications-adapter` needs
  PlayerNotifications 1.5.0+; the updater does not know that.
- Updating companion plugins. Realty's Plan extension is a separate plugin; the admin updates it, and
  Realty warns them (see "Realty's Plan extension").

## Anti-goals

- A plugin running with modules from a different release because an update was half applied.
- Blocking the main thread or startup on the network.
- Repeating the same notification at every check.

## Approaches considered

- **A. Updater inside each plugin (chosen).** Background check and download. Paper swaps the plugin
  jar at the next restart; the new version swaps its modules before loading them. Costs some wiring
  and a config section per plugin.
- **B. Launcher jar plus downloaded implementation.** Latest version in one restart, but both plugins
  need splitting, startup waits on GitHub, and API or `paper-plugin.yml` changes still need a jar update.
- **C. Separate updater plugin.** One place to manage everything, but another plugin to install,
  maintain and teach about every other plugin.

A was picked for the least restructuring and no startup dependency on GitHub. `PluginLoader` and
`PluginBootstrap` are not used: both run after Paper has opened the plugin jar, and library jars
cannot hold a main class or see other plugins' classes.

## Facts this relies on

- At startup, before opening a plugin jar, Paper looks in the update folder (`plugins/update` by
  default) for a jar with the same plugin name. It replaces the installed jar, renames it to the
  update's file name, and deletes the update. With several matches it takes the first it finds.
  A blank `settings.update-folder` in `bukkit.yml` disables this. Read from a September 2025 Paper
  checkout; **confirm on the 26.x build the plugins target**.
- `ModuleLoader` walks `modules/` recursively and by default accepts every `*.jar`, so waiting jars
  must not be kept under `modules/`.
- GitHub's release API gives each asset's name, size, download URL and `sha256:` digest. Anonymous
  callers get 60 requests per hour per IP address.

## Behaviour

### Modes

| `mode` | Checks | Tells admins | Downloads |
|---|---|---|---|
| `off` | no | no | no |
| `notify` (default) | yes | yes | only when an admin runs the download command |
| `auto` | yes | yes | yes |

A downloaded update always waits for the next restart.

Config, nested by each plugin in its own `settings.yml`:

```yaml
updates:
  mode: notify
  check-interval-hours: 6   # minimum 1
  pinned-version: ""        # e.g. "2.8.0"; empty means the newest release
```

Checking starts in the background soon after enable, then repeats at the interval. The repository is
fixed in the plugin's code, not in config. **(call)** All settings are read at startup only;
changing them needs a restart. **(call)**

In `off`, no scheduled check runs, but the check and download commands still work. An update already
waiting is still applied. **(call)**

### Pinning a version

Added at the user's request after approval; the details below are the author's calls.

- With `pinned-version` set, that release is the only one offered or downloaded, in every mode. Newer
  releases are not announced.
- Running the pinned version counts as up to date. An older running version updates to the pin.
- It never downgrades: a server already newer than the pin stays as it is, and the log says so.
- If the pin is not a version, is not among the listed releases, or is incomplete, nothing is
  updated and the reason is reported. It never falls back to another release.
- Quote the value. YAML reads an unquoted `2.10` as the number 2.1.
- A pin cannot stop an update that is already waiting: Paper installs it before the plugin reads its
  config. Delete the waiting jar from `plugins/update/` as well. The README must say this.
- After a bad update, reinstalling the old jars and pinning their version keeps `auto` from updating
  again.

### Choosing a release

1. List the repository's recent releases (one page of 100). Ignore drafts, pre-releases, and tags that
   are not versions. A leading `v` is accepted.
2. Keep versions newer than the running plugin. Versions compare numerically, part by part; a missing
   part counts as 0. A version with a `-` suffix sorts below the same version without one.
3. Take the newest **complete** one: it has the plugin jar and a jar for every installed module the
   plugin publishes, each with a SHA-256 digest.

CI attaches jars some minutes after a release is published, so an incomplete release is normal. It is
checked again next time. If a newer release was passed over, log which files it lacks, once per version.

The plugin declares which modules it publishes. Other modules in the folder are third-party and are
never touched and never hold up an update.

If a release drops a module that is installed, that release stays incomplete for that server. The log
names the module, and removing its jar unblocks the update. **(call)**

If the running version cannot be parsed, log a warning and do not check.
A running `-SNAPSHOT` build is notified but never updates automatically, so `auto` cannot replace a
development build. The download command still works. **(call)**

### Downloading ("staging")

Downloads run off the main thread, into a private work folder. Before anything is put in place, each
file must pass these checks:

- Its size and SHA-256 match what GitHub lists. Stop reading once the listed size is exceeded.
- Plugin jar: `paper-plugin.yml` or `plugin.yml` has the running plugin's name and the release's
  version. A wrong version would otherwise download again after every restart.
- Plugin jar: its `api-version` is not newer than the server's Minecraft version. Paper would refuse to
  load it, leaving the server without the plugin.
- Module jar: `module-manifest.yml` has the expected module name and host class.

Any failure discards the whole update, leaves the installed files alone, and is reported.

Once all files pass, they are put in place in this order:

```
plugins/Realty/updates/2.8.0/chat-adapter-2.8.0-all.jar     1. modules
plugins/update/realty-paper-2.8.0-all.jar                   2. plugin jar, last
```

The plugin jar is the commit point. If the server stops before step 2, the old version starts with its
old modules, and the leftovers are removed. The plugin jar must appear in the update folder in one
step (an atomic move, or for a folder on another disk, copy into a subfolder of it, which Paper ignores, and then rename).

- Staging a newer version replaces one that is still waiting. Remove the older plugin jar first, then
  its modules, so an interruption never leaves a plugin jar without its modules.
- If an admin has put their own jar for this plugin in the update folder, leave it alone, do not
  stage, and say so. Ours is recognised by its asset name plus a matching `updates/<version>/`
  folder, which exists even when no modules are installed. **(call)**
- If the update folder is disabled, staging fails with a message naming the `bukkit.yml` setting.
- The same version is not downloaded twice. Only one check or download runs at a time.

### Applying modules at startup

The plugin calls this on the main thread, before `ModuleLifecycleManager.load()` or `start()`. It is
local file work only.

1. Look for `updates/<running version>/`. The folder for the running version exists only if this
   release was staged, so modules can never be applied to the wrong plugin version.
2. For each waiting module whose name is still installed: copy it into `modules/` under a name not
   ending in `.jar`, rename it to its asset name, then delete other jars with that module name.
   If the asset name is already in use by that module, the rename replaces it.
3. Remove the folder when every module succeeded.
4. Remove other `updates/` leftovers, except a version whose plugin jar is still in the update folder.

Repeating these steps after a crash is safe: the new jar is in place before the old one is removed.
A module removed by the admin while the update was waiting is not brought back.

If a module cannot be swapped, log it as severe, keep the waiting copy for the next start, and let the
plugin continue. The old module may then load against the new plugin; refusing to start would be
worse. **(call)** This method never throws for file errors.

### Telling admins

- The library logs a new release, a staged update and failures to the plugin's log. Each distinct
  state is logged once, not at every check.
- It reports state changes to the plugin on the main thread, and exposes the current state.
- Each plugin shows the message in its own style: to online players with its update permission, and
  to those players when they join while an update is available or waiting.
- Each plugin adds three subcommands, using its own command framework: status, check, download.
- A message includes the installed version, the new version and the release page link.

No network answer, a rate limit or a server error counts as a failed check. Log it as a warning and
try again at the next interval; no quick retries.

### Realty's Plan extension

`realty-paper-plan-extension` (plugin name `RealtyPlanExtension`) is a separate plugin in `plugins/`,
built from the Realty repository at the same version and compiled against Realty's internals. An old
extension beside a new Realty can fail.

Updating it is left to the admin, and it never holds up a Realty update in any mode. Realty always
warns: when the extension is installed, every "available" and "staged" message, in the log and to
admins, says to replace the extension with the same version before restarting. Realty adds this in its
status callback, so the library needs no notion of companion plugins. **(call)** The warning is shown
only when the extension is installed. **(call)**

## Library shape

New package `updater`. Names are suggestions; keep it about this small.

```java
var source = new UpdateSource("MCCitiesNetwork/realty",
        "realty-paper-{version}-all.jar",
        Map.of("chat-adapter", "chat-adapter-{version}-all.jar",
               "query-service", "query-service-{version}.jar"));  // module name -> asset name

var updater = new PluginUpdater(this, source, settings, moduleDir, this::onUpdateStatus);
updater.applyStagedModules();   // main thread, before modules load
lifecycle.start();
updater.start();                // begins background checks unless mode is off

updater.checkNow();             // CompletableFuture<UpdateStatus>
updater.stage();                // CompletableFuture<UpdateStatus>
updater.status();               // last known state, safe from any thread
updater.close();                // from onDisable
```

- `{version}` is the release version without a leading `v`.
- `UpdateStatus` holds a state (unknown, up to date, available, staged, failed), the installed and new
  versions, the release URL and a message.
- Settings are a Configurate-serializable record, so plugins can nest them.
- HTTP uses the JDK client with timeouts and a generic `User-Agent`. JSON uses the Gson that Paper
  provides. No new runtime dependency.
- `close()` stops scheduled work and cancels a download without blocking shutdown for long. No
  callback is delivered after it.
- Reading a module's manifest already exists privately in `ModuleLoader`; share it, do not copy it.

## Security

- `auto` trusts anyone who can publish a release on the repository: their code runs on the server.
  The SHA-256 comes from GitHub too, so it catches damaged downloads, not a compromised account.
  State this in the README. It is one reason `notify` is the default.
- HTTPS only. Asset names come from the plugin's own patterns, never from the API response, and a
  version used in a path must be a parsed version, so a tag cannot escape the folder.
- A release that migrates the database may not be reversible by putting the old jar back, because
  `SchemaMigrator` refuses a newer database. The README should advise backups before using `auto`.

## Work in the plugins

Each repository is a separate change, in this order:

1. **plugin-infrastructure:** the updater, tests, README and AGENTS.md notes; publish it.
2. **Realty releases:** the release workflow currently attaches only `realty-rest` and
   `realty-web-dist`. Also build and attach `realty-paper-<v>-all.jar`, `chat-adapter-<v>-all.jar`,
   `essentials-adapter-<v>-all.jar`, `player-notifications-adapter-<v>-all.jar` and
   `query-service-<v>.jar`. Attach the Plan extension's shadow jar as well, so admins have a matching
   one to download. **(call)** Keep the existing two unchanged; other installers depend on them.
3. **Realty wiring:** settings, `applyStagedModules()` before `moduleManager.start()`, commands,
   permission, messages, join notice, and the Plan extension warning. Note it in Realty's README.
4. **player-notifications wiring:** the same. Its v1.5.0 release already has the right assets:
   `player-notifications-paper-<v>.jar`, `discord-adapter-<v>-all.jar`,
   `essentials-mail-converter-<v>-all.jar`. Its version comes from `gradle.properties`, not the tag,
   so the release must be cut with the matching version.

The first version containing the updater must be installed by hand.

## Testing

In this library, against a local HTTP server and temporary folders:

- Version ordering, `v` prefixes, snapshots and unparseable tags.
- Pinning: older, equal and newer than the running version, missing, incomplete and invalid pins.
- Release choice: incomplete newest release, missing digest, pre-release, third-party module present.
- Rejection of a wrong hash, size, plugin name, plugin version, `api-version` or module name, with the
  installed files untouched.
- Interruption before the plugin jar is placed, and partway through applying modules, then a rerun.
- Modules renamed by the admin, removed while waiting, and staged for a different version.
- An admin's own jar in the update folder; a disabled update folder.
- `off`, `notify` and `auto`, and no repeat notifications.

Before the first plugin release, do one real update on a Paper 26.x server, including on Windows,
where open jars cannot be replaced.

## Left to the builder

Class breakdown, exact log and message wording, HTTP timeouts, command names in each plugin, and how
the background work is scheduled.
