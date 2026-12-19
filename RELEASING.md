# Releasing

Releases are built by GitHub Actions (`.github/workflows/release.yml`) when a version tag is pushed.

`main` is protected: changes reach it only through a pull request whose `build` check has passed.
Version tags `v*` are protected too: once pushed, they cannot be moved or deleted.

1. Start a branch from the latest `main`:

   ```bash
   git switch main
   git pull
   git switch -c release-1.2.3
   ```

2. Set the new version in `pom.xml` (`<version>`), and in the header line of `docs/USER_GUIDE.md`.
3. Build (`scripts/package.sh`), run the self test in Fiji (see README, "Self test") and click
   through `docs/RELEASE_CHECKLIST.md`.
4. Add a section `## [x.y.z] - YYYY-MM-DD` at the top of `CHANGELOG.md`.
5. Commit and push the branch:

   ```bash
   git commit -am "Release 1.2.3"
   git push -u origin release-1.2.3
   ```

6. On GitHub, open a pull request from `release-1.2.3` into `main`. When the `build` check is
   green, merge it.
7. Tag the merged state of `main` and push the tag:

   ```bash
   git switch main
   git pull
   git tag v1.2.3
   git push origin v1.2.3
   ```

The workflow checks that the tag matches `pom.xml`, runs `scripts/package.sh` and publishes a
GitHub Release named "Multi Undo x.y.z" with `Multi_Undo-x.y.z.zip` attached and the CHANGELOG
section as its text. If the tag does not match, the workflow fails and nothing is published.
Because tags are protected, the simplest fix is the next patch version (fix, then release
`x.y.z+1`). To reuse the number instead, a repository admin disables the tag ruleset
(Settings > Rules > Rulesets), deletes the tag (`git push --delete origin v1.2.3`,
`git tag -d v1.2.3`) and enables the ruleset again before tagging anew.

To try the packaging locally: `scripts/package.sh` (needs Maven) writes `dist/Multi_Undo-x.y.z.zip`.
