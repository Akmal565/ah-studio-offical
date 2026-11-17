# CI install

`.github/workflows/postpatch-verify.yml` is the real CI workflow. Its content is
deliberately collapse-proof (no multi-line block scalars) so it can be installed or
repaired through a mobile web edit: open this file, copy everything, paste it into
the workflow file. Even if an editor collapses block bodies, nothing here can break.

If you can mint a PAT with the `workflow` scope, pushing the workflow file via git
also works and needs no web edit.
