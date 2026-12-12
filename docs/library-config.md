# Manage the personal library in Git

Open **Settings → Sync → Library as TOML** on desktop or **More → Sync → Library as TOML** on Android. A sync account is optional.

1. Review commands, notes, addresses and file paths for sensitive information. Choose **Export** and select a trusted folder without previous snapshot files. Existing files are never replaced. Android needs a document provider that supports creating files with their exact names.
2. Review all six UTF-8 files before committing. For another export, choose a fresh directory, compare it against the tracked files and copy the reviewed snapshot into the working tree. Keep the six files together.
3. On the destination, choose **Import** and select the directory. Review the counts and the before/after values of every change, including the two ordering records. Cancel to leave the vault untouched. If another edit or sync changed the vault, start a new preview.
4. Only acknowledge and apply a snapshot you trust. Import replaces the personal library. **Entries missing from the snapshot are permanently deleted, bypassing Trash.** Changes can sync to other devices. Back up the current library before importing.

Import saves records without running commands or starting connections. Check the addresses that will receive credentials, jumps, agent forwarding, production tags, shell paths, file transfers and tunnel bindings. An autostart tunnel can start on the next unlock. Editing a running forward changes its configuration for the next activation.

## Restoring a synced snapshot

Let each device finish syncing before restoring an earlier snapshot. After a synced deletion, Skerry keeps the authenticated deletion version and device ID for that library ID and type in encrypted local vault metadata. Importing the same ID again can then replace the deletion on the server. The files cannot set sync versions. Devices that already discarded the deletion with an older client may lack this history. Verify the restored entries on another device before discarding your backup.

## What stays private

Credential payloads, private keys, trust decisions, history, team spaces and sync settings are outside this format. A host references existing vault credentials by ID. The destination must already have the referenced records. Snippet vault placeholders remain literal. A Git checkout alone cannot restore the vault.

The files contain **plaintext**, including command bodies and notes. Skerry rejects some obvious inline secrets such as password assignments and private key markers. No scanner can identify every secret in arbitrary text. Use vault references and inspect the files before sharing. Treat the directory and its history as sensitive.

## Version 1

| File | One record per |
| --- | --- |
| `hosts.toml` | Host, including its tags, group and optional credential or jump IDs |
| `tunnels.toml` | Forward, linked by `hostId` |
| `snippets.toml` | Snippet with command, tags and folder |
| `runbooks.toml` | Runbook with ordered command or transfer steps and policy |
| `layout.toml` | Workspace, with `hostOrder`, `groups` and `remoteDesktopGroups` |
| `order.toml` | Library, with ordered `snippets` and `runbooks` ID lists |

Every file starts with `version = 1` and ends with a separate `# end` line so a truncated file fails validation. An empty collection has only these lines. Each of the last two files has exactly one record. For example, a small snippet file can contain

```toml
version = 1

[[record]]
id = "list-files"
label = "List files"
command = "ls -la"
tags = ["inspect"]
# end
```

Include `"list-files"` in the `snippets` array of `order.toml`. When adding or removing entries, update the corresponding order array and any links. Each order array lists every ID of that kind once. IDs are unique across the vault. Changing an ID means removing one entry and adding another. Export sorts records by ID and fields by name, independently of display order.

Start from an export to see all available fields. The reader accepts a restricted TOML syntax with one assignment per line, bare field names, double-quoted basic strings, decimal integers, booleans, arrays and inline tables. Use `\n` inside strings for line breaks. Runbook steps use inline tables with `kind = "command"` or `kind = "transfer"`. Omit optional values instead of writing null. Unknown fields, unsupported versions and duplicate keys fail validation. Comments and custom formatting are discarded on export.

The limit per file is 1 MiB, 2,000 records, 50,000 values and 16 levels of nesting. A failed export can leave partial files if the provider refuses cleanup. Use a fresh directory for a retry. There is no background watcher.
