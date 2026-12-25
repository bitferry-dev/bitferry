### Fixes

- Potential data corruption on volume wipe
- Proper Rclone inclusion filter termination
- Simulated destructive initialization


# 0.4.0

### Fixes

- GUI wizard stumble on restore task creation
- GUI crash on exit while a tooltip is showing (JavaFX 27 on GTK)
- GUI double toolbar paint glitch on unmaximizing windows on Linux

### GUI

- Separate show stale tasks option
- UX improvements


# 0.3.0

### CLI

- Backends version output in verbose version

### GUI

- Islands theme
- Volume picker dialog
- Custom uniform message dialog
- Volume-relative directory selector enforcement
- General UI improvements
- Performance tweaks

### Distributions

- Bundled Rclone update to 1.76.1

### Support

- USDT (TRC-20): TLnrtUE9WaJYiWwKvGw1txe5mfBAaPmMJv
- USDT (TON): UQALTn3SqhobZ_6J4xsQVQUcQ5-vdA31rJsqfOxXCJO4wtXB


# 0.2.0

### Fixes

- GUI freeze cases
- Password rotation on rejected command
- Slow encrypted endpoint probing for Rclone-backed tasks

### Core

- Endpoint chaining for task creation/modification

### CLI

- Advertized wiping of existing Restic repository
- Exit status corrections

### GUI

- Themes
- Task creation wizard
- Persistent row sorting
- Single application instance
- Basic keyboard shortcuts
- Stale tasks display wired to the verbosity state


# 0.1.0

- Initial release

### Distributions

- Primary targets: Windows-x64, Linux-x64 (more targets are built but not tested)
- Bundled Rclone version 1.76.0
- Bundled Restic version 0.20.0