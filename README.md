# Bitferry - file synchronization/backup automation

<div align="right"><i>Ein Backup ist kein Backup</i></div><br><br>

[Bitferry](https://bitferry.org) is a task-based file synchronization and backup automation tool built on top of [Rclone](https://rclone.org) and [Restic](https://restic.net) utilities.

What makes Bitferry different from just running the backend tools directly is the way it tracks the data locations.

The core idea that drives Bitferry is the conversion of full (absolute) endpoints' paths into the volume-relative ones, where the volume is a data file which is put along the endpoint's data and denotes the root of the directory hierarchy. This makes data position-independent which means that Bitferry is then able to restore the tasks' source-destination endpoint connections in spite of the volume location changes, which is a likely scenario in case of portable storage (different UNIX mount points, Windows drives etc.).


## Use cases

* Maintain an update-only files copy in a separate location on the same site

* Maintain offline secure two way file synchronization between two offsites

* Maintain an incremental files backup on a portable medium with multiple offsite copies of the repository


## Features

* Multiplatform (Windows / UNIX) operation

* Automated task-based data processing

* One way / two way data synchronization

* Recursive directory copy / update / synchronize

* Incremental directory backup with snapshotting and retention

* File/repository password-based end-to-end encryption

* Command line and graphical frontends

* Operating system keyring / per-volume vault password storage

* Online cloud storage relay

* Offline portable storage (USB flash, HDDs, SSDs etc.) relay with the automatic media change detection


## Purpose

Suppose you have a (large amount of) data which needs to be either distributed across many storages or simply backed up. For example, consider a terabyte private media archive one can not afford to lose.

As the data gets periodically updated, there is a need for regular synchronization. When the use of online cloud storage is not an option due to storage space or security reasons, the good ol' offline backing up comes back into play.

A sane backup strategy mandates the data copies to be physically separated - be it a next room (building, city or planet) computer or just an external drive. Or, even better, the two computers' storages - a primary, where all activity takes place, a mirror storage which holds the backup, and a portable storage (USB flash drive, external HDD or SSD - whatever) which serves as both an intermediate storage and a means of propagating the changes between the primary and the mirror.

In a more complex scenario there may be multiple one-way or two-way point-to-point data transfer routes between the storages, employing the portable storage as a "shuttle" or a "ferry" - which is exactly where the Bitferry name comes from.

This time-honored practice of moving data by physically carrying it around is affectionately known as the [sneakernet](https://en.wikipedia.org/wiki/Sneakernet). Its most cinematic incarnation is perhaps the 1995 cyberpunk movie *[Johnny Mnemonic](https://en.wikipedia.org/wiki/Johnny_Mnemonic_(film))*, where the protagonist is a human data courier carrying sensitive information in his head - well, Bitferry does essentially the same, except it is a file on a USB stick rather than an overloaded brain.

All in all, every such data route boils down to copying or synchronizing the contents of two local directories or maintaining an incremental backup of them. However, since the portable storage is involved, the actual file paths may change between the runs as a storage can be mounted under different mount points on *NIX systems or change the disk drive on Windows systems. Besides, the portable storage may be compromised while carrying confidential data which calls for the end-to-end encryption on the data routes.

While the [Rclone](https://rclone.org) and [Restic](https://restic.net) themselves are great tools for local file synchronization and backup, typing the command lines to be executed in this case becomes tedious and error prone where the possible cost of error is a backup corruption due to wrong paths or misspelled flags.

This is where [Bitferry](https://bitferry.org) comes in.
It is designed to automatize the Rclone and Restic operations by memorizing the task definitions and detecting the proper source and destination locations wherever they are, regardless of where the involved storages appear the next time.


## Implementation

Bitferry itself is written in the [Java](https://openjdk.org) programming language organized as a set of the Java platform modules: the core library along with the two frontends - the command line interface and the graphical one. Being a Java code, Bitferry requires the platform-specific Java runtime, version 25 or higher, which however is bundled with every installer so no separate runtime installation is needed.

The source code is hosted on [GitHub](https://github.com/bitferry-dev/bitferry) and the binary releases in form of the platform-specific packages (the Windows MSI installer, the Linux AppImage, the macOS DMG and the portable zip/tar.gz archives) are produced by the [Gradle](https://gradle.org) build.

In addition, the platform-specific [Rclone](https://github.com/rclone/rclone/releases) and [Restic](https://github.com/restic/restic/releases) executables ship inside the installers. The portable archives resolve them through the `RCLONE` and `RESTIC` environment variables or through the `PATH` directory list.


## Kickstart

### Install Bitferry

Download the release package for your platform from the [releases](https://github.com/bitferry-dev/bitferry/releases) page and install it:

* Windows -- run the MSI installer. It installs the application for the current user (no administrator rights required), puts the `bitferry` command line launcher on the user `PATH` and adds the Start Menu shortcut launching the graphical frontend. Alternatively, under Git Bash the online installer `curl -fsSL https://bitferry.org/install.sh | sh` downloads the MSI into the `Downloads` directory for the regular installation

* Linux -- `curl -fsSL https://bitferry.org/install.sh | sh` downloads the latest AppImage, verifies its checksum and performs the per-user installation described below; re-running the command upgrades in place (options are passed after `| sh -s --`, see `--help`: `--version X.Y.Z` pins the release, `--dir DIR` places the plain AppImage without the desktop integration, `--force` reinstalls). Otherwise, make the downloaded AppImage executable and run it (just don't forget to make it executable with `chmod +x` before running). The optional `--install` option integrates it with the desktop environment and the `PATH` (the `--uninstall` option undoes that), while running the AppImage directly keeps working as is

* macOS (Apple Silicon) -- `curl -fsSL https://bitferry.org/install.sh | sh` downloads the latest DMG, verifies its checksum and installs the application into the Applications folder, additionally exposing the command line frontend through `~/.local/bin/bitferry`. Otherwise, open the DMG and drop `bitferry` into the Applications folder. The application is ad-hoc signed and not notarized, so macOS requires an explicit permission to open it on the first launch; the command line frontend stays inside the bundle as `bitferry.app/Contents/MacOS/bitferry` and is not added to the `PATH` by the manual installation. This build, like the ARM64 Linux AppImage, is not tested yet

* Any platform, without an installation -- unpack the portable zip/tar.gz archive and run the `bitferry` launcher from its `bin` directory. The archive carries the application jars and the launcher scripts only, so it needs a Java 25 runtime and the Rclone and Restic executables (resolved through the `RCLONE` and `RESTIC` environment variables or through the `PATH` directory list); the graphical frontend also needs the OpenJFX runtime placed into the archive's `lib` directory

The installers carry their own Java runtime along with the bundled backend tools, so nothing else needs to be installed. The following examples assume the `bitferry` launcher is accessible through the `PATH` directory list.

### Run the graphical frontend

* Windows -- launch the `Bitferry` Start Menu shortcut, or run `bitferry-gui` from the command line

* Linux -- launch the `Bitferry` desktop menu entry (created by the AppImage `--install`), run the AppImage with the `--gui` argument, or run `bitferry --gui` from the command line

* macOS -- launch `bitferry` from the Applications folder (opening the bundle starts the graphical frontend)

On the **Tasks** tab, use **Wizard** for guided setup or **New** for the advanced form. The link button reuses an existing task’s endpoint. Enable **Show stale tasks** to see tasks with missing volumes. Choose **⋮ → Theme** to switch themes.

**Enter** starts the checked tasks when no control handles it. On a selected task row it opens Modify. Other shortcuts include **F9** to execute checked tasks, **Ctrl+Enter** for the selected task, **Shift+F9** to abort, **F5** to reload and **Ctrl+Shift+S** to toggle simulation. Use Command in place of Ctrl on macOS. Leaving simulation reloads the stored volumes and discards simulated changes.

### Prepare source Bitferry volume for a mounted local filesystem

```shell
bitferry create volume /data
```

> On Windows the command looks the same, only the path differs, e.g. `bitferry create volume D:\data`.

The [JSON schema for volume format 0](https://bitferry.org/schemas/volume-v0.schema.json) describes the `.bitferry` file in the volume root. Replacing it discards its stored tasks and vault tokens. Back it up first. CLI replacement requires both `--force` and `--replace-storage`.

### Prepare destination Bitferry volume for a mounted portable storage

```shell
bitferry create volume /mnt/usb-drive
```

> On Windows the portable storage is just another drive letter, e.g. `bitferry create volume E:\`.

The volumes are discovered automatically upon the start at the mounted filesystem roots, in the user's home directory and in the additional locations maintained through the GUI or the `BITFERRY_PATH` environment variable.

### Ensure the volumes are intact

```shell
bitferry
```

```
# Intact volumes
  71410d3d    /data
  db43d979    /mnt/usb-drive
```

### Create a (Rclone) replication task

```shell
bitferry create task replicate /data /mnt/usb-drive/backup
```

> On Windows, e.g. `bitferry create task replicate D:\data E:\backup`.

The task family offers the copy, update, replicate (one way synchronization) and equalize (two way synchronization) operations on top of Rclone along with the incremental backup and restore ones on top of Restic. The `-e` switch encrypts the destination with the `@default` profile and the password prompted interactively; `-d` is its counterpart that decrypts an already-encrypted source. `--encrypt` and `--decrypt` do the same with an explicit profile (`@default`, `@extended`) or raw Rclone crypt options, which makes each of them mutually exclusive with its shorthand.

The quick reference of the task operations (the short aliases in parentheses):

| Operation | Backend | Direction | Extraneous files in destination | Typical use case |
| --- | --- | --- | --- | --- |
| `copy` (`c`) | Rclone | one way | left as is | Copy new and changed files, even if the destination is newer |
| `update` (`u`) | Rclone | one way | left as is | Copy new and changed files while preserving newer destination files |
| `replicate` (`s`) | Rclone | one way | deleted (destination is made an exact mirror of the source) | Maintain the identical 1-way replica of the source |
| `equalize` (`e`) | Rclone | two way | synchronized in both directions | Reconcile the changes made on either side between the two offsites |
| `backup` (`b`) | Restic | one way, into the repository | managed through the snapshots and the retention policy | Deduplicated incremental backup with the point-in-time recovery |
| `restore` (`r`) | Restic | out of the repository | not applicable | Extract the snapshots (or their subsets) back to the filesystem |

With `@default`, Copy skips files whose size and modification time match within the one-second tolerance. To transfer every selected file, explicitly pass `--execute=--ignore-times`.

Beyond the execution of the tasks themselves, the `bitferry serve` command performs the service operations on the matched tasks and repositories - the integrity checks, the snapshot retention and the repository pruning - while the `bitferry repair` one remedies the occasional backend inconsistencies, e.g. removes the stale Restic repository locks.

Endpoint chaining lets you reuse the source or destination of another task. Substitute `@<tag>:src` or `@<tag>:dst` for a path during creation. Bitferry copies the endpoint and compatible settings at creation time. The tasks run independently.

For Restic restores, choose either include or exclude patterns. When upgrading an Equalize task with includes, review the [0.4.1 upgrade notes](CHANGES.md#041) before the next run.

### Review the changes

```shell
bitferry
```

```
# Intact volumes
  71410d3d    /data
  db43d979    /mnt/usb-drive

# Intact tasks
  80709087    replicate :71410d3d: --> :db43d979:backup
```

### Perform a dry run of the specific task

```shell
bitferry execute -vn 807
```

Here `-n` requests the dry run (make no on-disk changes) and `-v` produces the verbose output; `807` is the partial task tag matched against the full `80709087` one.

<details>
<summary>...</summary>

```
[1/1] 80709087  replicate :71410d3d: --> :db43d979:backup
rclone sync --filter "- .bitferry*" --filter "- .bitferry*/**" --config /dev/null --verbose --progress --dry-run --metadata /data /mnt/usb-drive/backup
2026/11/22 10:55:23 NOTICE: LICENSE: Skipped copy as --dry-run is set (size 14)
2026/11/22 10:55:23 NOTICE: NOTES.txt: Skipped copy as --dry-run is set (size 15)
2026/11/22 10:55:23 NOTICE: README.md: Skipped copy as --dry-run is set (size 30)
Transferred:            3 / 3, 100%
Elapsed time:         0.0s

    ok success

All 1 task(s) executed successfully.
```

</details>

### Process all intact tasks in sequence

```shell
bitferry execute -v
```

<details>
<summary>...</summary>

```
[1/1] 80709087  replicate :71410d3d: --> :db43d979:backup
rclone sync --filter "- .bitferry*" --filter "- .bitferry*/**" --config /dev/null --verbose --progress --metadata /data /mnt/usb-drive/backup
2026/11/22 10:55:26 INFO  : LICENSE: Copied (new)
2026/11/22 10:55:26 INFO  : NOTES.txt: Copied (new)
2026/11/22 10:55:26 INFO  : README.md: Copied (new)
Transferred:            3 / 3, 100%
Elapsed time:         0.0s

    ok success

All 1 task(s) executed successfully.
```

</details>

### Observe the result

```shell
ls -l /mnt/usb-drive/backup
```

> On Windows, use `dir E:\backup` instead.

<details>
<summary>...</summary>

```
-rw-r--r-- 1 user user 14 nov 22 10:55 LICENSE
-rw-r--r-- 1 user user 15 nov 22 10:55 NOTES.txt
-rw-r--r-- 1 user user 30 nov 22 10:55 README.md
```

</details>

### Rely on the exit status

The commands exit with `0` on success, `2` on a usage error, `3` when some of the matched tasks completed with tolerated warnings (`execute` and `serve`) and `1` on a failure -- including a volume that could not be restored and a storage that could not be committed after the run.

### Examine the detailed usage instructions

```shell
bitferry --help
```

<details>
<summary>...</summary>

```
Usage: bitferry [-hnqvV] [--debug] [--force] [COMMAND]
Project home: https://bitferry.org
File synchronization/backup automation tool.
      --debug     Be extra verbose (produce the most output including exception
                    traces).
      --force     Allow potentially dangerous operations.
  -h, --help      Show this help message and exit.
  -n, --dry-run   Make no on-disk changes (simulation mode).
  -q, --quiet     Be quiet (produce the least output).
  -v, --verbose   Be verbose (produce more output).
  -V, --version   Print version information and exit.
Commands:
  info, i     Print information on available volumes and tasks.
  create, c   Create volume/task entity.
  delete, d   Delete volume/task entities.
  modify, m   Modify volume/task entities.
  execute, x  Execute tasks matched by specified (partial) tags.
  serve, s    Perform service tasks (integrity check, retention, pruning) on
                matched tasks or repositories.
  repair      Execute backend repair operations on the matched tasks (e.g.
                removing the stale repository locks).
```

</details>

## Links

* The full documentation resides in the built-in command line help: run `bitferry --help` and drill down into the subcommand help screens (e.g. `bitferry create task --help`) for the complete reference of the volume and task management options

* Bugs and feature requests are welcome at the [issue tracker](https://github.com/bitferry-dev/bitferry/issues)

* The Bitferry builds upon [Mclone](https://github.com/okhlybov/mclone) project's basic ideas.

* Bitferry itself is distributed under the terms of the [BSD 3-Clause "New" or "Revised" License](https://github.com/bitferry-dev/bitferry/blob/master/LICENSE)

  The packaged distributions however bundle the third-party components which are governed by their own licenses:

  * The [OpenJDK](https://openjdk.org/legal/gplv2+ce.html)/[OpenJFX](https://openjfx.io/) Java runtime which powers the application itself - the GNU General Public License, version 2, with the Classpath Exception; the runtime images carry the complete third-party legal notices in their `legal` directory

  * The [Rclone](https://github.com/rclone/rclone/blob/master/COPYING) project - the [MIT License](https://opensource.org/license/mit)

  * The [Restic](https://github.com/restic/restic/blob/master/LICENSE) project - the [BSD 2-Clause License](https://opensource.org/license/bsd-2-clause)


## The rest is about to come

*Cheers!*

Oleg A. Khlybov <fougas@mail.ru>
