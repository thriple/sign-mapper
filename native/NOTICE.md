# Third-party code: Brush

`native/crates/` holds crates from Brush (https://github.com/ArthurBrussee/brush), Apache License 2.0
(see `native/LICENSE`), copied at commit d43bd1e6b232c4d85112bdf7ad1c317b3973915e.
`native/Cargo.toml` and `native/Cargo.lock` started as Brush's workspace files.

The first commit that added them is an untouched copy. Changes since then are listed below and can be
seen with `git log -p -- native/crates native/Cargo.toml`.

## Changes made for Memap
- Workspace (`native/Cargo.toml`): only the crates below plus Memap's `memap-splat`; no default app;
  release builds stripped.
- Not copied: Brush's apps (UI, CLI, web, C interface), `brush-process` (replaced by `memap-splat`),
  `brush-rerun` (debug logging), `colmap-reader`, `lpips`, `lpips-convert`, `rrfd` (file dialogs),
  `brush-bench-test`.
- `brush-train`: LPIPS loss removed (it built 29 MB of network weights into the library).
- `brush-dataset`: COLMAP format removed (Memap writes Nerfstudio datasets).
- `brush-vfs`: data sources removed (file pickers and URL download); Memap passes a folder path.
