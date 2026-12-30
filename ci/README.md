# Build workflow

GitHub only lets workflow files be added by an account with the `workflow` permission, so the
build workflow lives here. To turn on automatic APK builds, move `ci/debug_build.yml` to
`.github/workflows/debug_build.yml` (on github.com: open the file, click the pencil, and change
its name to `.github/workflows/debug_build.yml`, then commit).

After that every push builds debug APKs; download them from the run's *Artifacts* on the
Actions tab.
