# Releasing

Releases are built by GitHub Actions (`.github/workflows/release.yml`) when a version tag is pushed.

1. Set the new version in `pom.xml` (`<version>`), and in the header line of `docs/USER_GUIDE.md`.
2. Build (`scripts/package.sh`), run the self test in Fiji (see README, "Self test") and click
   through `docs/RELEASE_CHECKLIST.md`.
3. Add a section `## [x.y.z] - YYYY-MM-DD` at the top of `CHANGELOG.md`.
4. Commit, then tag and push:

   ```bash
   git tag v1.2.3
   git push origin main v1.2.3
   ```

The workflow checks that the tag matches `pom.xml`, runs `scripts/package.sh` and publishes a
GitHub Release named "Multi Undo x.y.z" with `Multi_Undo-x.y.z.zip` attached and the CHANGELOG
section as its text. If the tag does not match, the workflow fails and nothing is published:
delete the tag (`git push --delete origin v1.2.3`, `git tag -d v1.2.3`), fix, and tag again.

To try the packaging locally: `scripts/package.sh` (needs Maven) writes `dist/Multi_Undo-x.y.z.zip`.
