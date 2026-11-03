# Skills file workspaces

`/api/skill-workspaces` uses the existing authenticated platform account and resource ownership checks. The wire types are in `studio-contracts/typescript/skill-workspace.ts`. Draft and published revision numbers are strings. Pagination is performed by SQL across the complete owner's result set, with page sizes 12, 24 or 48.

`skill-workspace` resource rows hold editable draft metadata, immutable file indices and bundle digests. `agent-resource` rows are only created or advanced by publish. A draft uses a separate internal resource ID; its public Skill ID is retained when publishing and editing. MySQL remains the configuration authority. Private MinIO objects under `skill-workspaces/<tenant>/<space>/<owner>/<sha256>.json` contain exact Base64 bytes. No connection is held during remote object I/O or static-analysis subprocesses. Historical Agent resource pins are not rewritten.

For the first draft of an existing published Skill, send `expectedRevision: "0"` and the `basePublishedRevision` returned by the viewed detail. Both the initial check and the final write transaction compare that explicit baseline. A newer legacy publication cannot silently become the baseline of stale content while MinIO I/O is in progress. Existing draft edits use their draft revision.

Save accepts incomplete content but rejects unsafe paths, duplicate or conflicting paths, invalid Base64/hash and storage limits: 128 files, 1 MiB each, 2 MiB total decoded. Publication revalidates the saved digest and expected draft revision. Idempotency receipts distinguish changed payloads. Instruction-only publication works without sandbox policies. Script drafts can be saved without a policy; executable script publication is explicitly unavailable until the independent sandbox runtime is connected. This does not claim runtime validation.

## File import and export

JSON and ZIP imports first return directory metadata, conflicts, candidate validation and a preview digest. Applying an import requires the same preview and explicit replace/rename/skip choices for every collision. Imported IDs, permissions, publication state and execution policies are ignored. ZIP entries are parsed in memory; paths, Unix symlinks and special files, encryption, count/size limits and central/local directory consistency are checked. Entries are never extracted or executed.

`GET /:id/export` and `GET /:id/versions/:revision/export` return reimportable JSON without identity, permission or policy fields. Binary attachments retain Base64 bytes and are never forced through UTF-8 decoding. File rename/delete/edit can be saved as a complete draft snapshot guarded by `expectedRevision`; upload uses `POST /:id/files` with explicit conflict resolution.

## Static validation tools

Markdown uses the bounded platform rule set `studio-skill/1`: heading level jumps, whitespace, tab indentation, fenced blocks and package-local inline/reference-style links. Inline code and fenced examples are excluded from link checks. Diagnostic overflow fails closed rather than allowing earlier warnings to hide later errors. Warnings do not require YAML front matter. References to unavailable attachments are errors. The current official execution adapter only loads SKILL.md; required attachment references therefore block publication rather than falsely claiming the runtime can read them.

Python checks and formatting use trusted [Ruff 0.14.3](https://pypi.org/project/ruff/0.14.3/), with `--isolated --no-cache`, an explicit target version and source sent via stdin. No uploaded Python is executed, no uploaded dependencies are installed, no uploaded Ruff configuration is loaded. Undefined names/syntax errors are blocking; noncritical lint issues are warnings. Formatting returns a candidate before/after/diff and never saves. The user applies a candidate via the regular guarded draft save.

Set `STUDIO_SKILL_RUFF_PATH` to the absolute trusted binary path. Missing/mismatched tooling returns an explicit diagnostic. The tool version is checked before use; execution has a five-second deadline, a two-process concurrency bound and bounded captured output. Production should provide the trusted tool as an immutable build artifact.

Reproducible development setup (trusted tool only):

```sh
python3 -m venv .local/toolchains/skill-checks
.local/toolchains/skill-checks/bin/python -m pip install ruff==0.14.3
.local/toolchains/skill-checks/bin/ruff --version
```

The macOS x86_64 wheel used for the local controlled check is `ruff-0.14.3-py3-none-macosx_10_12_x86_64.whl`, verified against the official PyPI SHA256 `b6fd8c79b457bedd2abf2702b9b472147cd860ed7855c73a5247fa55c9117654`. Other platforms require their matching official wheel, not this hash.

Tests: `SkillWorkspaceApiTest` covers the H2/resource authority and controlled in-memory blob store. Pass `-Dstudio.test.ruff=/absolute/path/to/ruff` to include real static-tool verification. These tests are not live model, MinIO deployment or browser acceptance.
