#!/usr/bin/env python3
"""Exercise a fresh verification runner without contacting GitHub or publishing."""

import json
import os
import subprocess
import tempfile
import unittest
from contextlib import chdir
from pathlib import Path
from unittest.mock import patch

import release_verification as release


class ReleaseVerificationTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.files = {"crap-java-1.0.0.jar": b"cli", "SHA256SUMS": b"manifest", "SHA512SUMS": b"manifest"}
        for name in ("core", "cli", "maven-plugin", "gradle-plugin"):
            self.files[f"crap-java-{name}-1.0.0.cdx.json"] = b"sbom"
        self.files.update({name + ".asc": b"signature" for name in list(self.files)})
        original = self.root / "target/release-assets"
        original.parent.mkdir()
        self.download(original)
        self.draft = {
            "tag_name": "v1.0.0", "draft": True, "prerelease": False,
            "assets": [{"name": path.name, "state": "uploaded", "digest": release.file_digest(path)}
                       for path in original.iterdir()],
        }
        self.enterContext(patch.dict(os.environ, {
            "GITHUB_REPOSITORY": "owner/project", "GITHUB_SHA": "abc", "RELEASE_COMMIT": "abc",
            "RELEASE_TAG": "v1.0.0", "RELEASE_VERSION": "1.0.0", "GITHUB_OUTPUT": str(self.root / "outputs"),
        }))
        self.enterContext(patch.object(release, "output", side_effect=self.output))
        self.enterContext(patch.object(release, "run", side_effect=self.run_command))
        self.commands = []
        self.failure = None
        self.tags = "v1.0.0\nv0.9.9"
        self.tag_commit = "abc"
        with chdir(self.root):
            release.record("v1.0.0")
        outputs = dict(line.split("=", 1) for line in (self.root / "outputs").read_text().splitlines())
        os.environ["RELEASE_DRAFT_ID"] = outputs["draft_id"]
        os.environ["RELEASE_BUNDLE_SHA256"] = outputs["bundle_sha256"]

    def download(self, path):
        path.mkdir()
        for name, content in self.files.items():
            (path / name).write_bytes(content)

    def output(self, *args):
        if args[:4] == ("gh", "release", "view", "v1.0.0"):
            return json.dumps({"databaseId": 42, "isDraft": True, "tagName": "v1.0.0"})
        if args == ("git", "rev-parse", "HEAD"):
            return "abc"
        if args == ("git", "rev-parse", "refs/tags/v1.0.0^{}"):
            return self.tag_commit
        if args[:2] == ("git", "tag"):
            return self.tags
        if args[:2] == ("git", "show"):
            return "1234567890"
        if args == ("gh", "api", "repos/owner/project/releases/42"):
            return json.dumps(self.draft)
        self.fail(f"Unexpected query: {args}")

    def run_command(self, *args):
        self.commands.append(args)
        if self.failure in args:
            raise subprocess.CalledProcessError(1, args)
        if args[:3] == ("gh", "release", "download"):
            self.download(Path(args[-1]))
        elif args[:2] == ("bash", ".github/scripts/verify-publication.sh"):
            directory = Path(args[-1])
            directory.mkdir()
            for name in ("cli", "core", "maven-plugin", "gradle-plugin"):
                (directory / f"crap-java-{name}-1.0.0.jar").write_bytes(name.encode())
            if self.failure == "wrong cli":
                (directory / "crap-java-cli-1.0.0.jar").write_bytes(b"other")
            if self.failure == "draft edited":
                self.draft["assets"][0]["digest"] = "changed"
        elif args[:3] == ("gh", "attestation", "verify"):
            self.assertTrue(Path(args[3]).is_file())
            self.assertIn("owner/project/.github/workflows/release.yml", args)
            self.assertEqual(args[args.index("--source-digest") + 1], "abc")
        elif args[0] == "gh" and "PATCH" not in args:
            self.fail(f"Unexpected GitHub operation: {args}")

    def attempt(self):
        with tempfile.TemporaryDirectory() as runner:
            release.verify("v1.0.0", Path(runner))

    def assert_no_promotion(self):
        self.assertFalse(any("PATCH" in cmd for cmd in self.commands))

    def test_retry_uses_only_the_original_publication(self):
        self.failure = ".github/scripts/verify-publication.sh"
        with self.assertRaises(subprocess.CalledProcessError):
            self.attempt()
        self.assert_no_promotion()
        self.failure = None
        self.attempt()
        checks = [cmd for cmd in self.commands if cmd[1] == "attestation"]
        self.assertEqual(8, len(checks))
        for module in ("crap-java", "crap-java-core", "crap-java-maven-plugin", "crap-java-gradle-plugin"):
            predicates = ["https://cyclonedx.org/bom" in cmd for cmd in checks
                          if Path(cmd[3]).name == f"{module}-1.0.0.jar"]
            self.assertCountEqual([True, False], predicates)
        self.assertEqual([("gh", "api", "--silent", "--method", "PATCH", "repos/owner/project/releases/42",
                           "-F", "draft=false", "-f", "make_latest=true")],
                         [cmd for cmd in self.commands if "PATCH" in cmd])

    def test_stale_tag_or_wrong_commit(self):
        self.tag_commit = "wrong"
        with self.assertRaisesRegex(ValueError, "commit|point to"):
            self.attempt()
        self.tag_commit = "abc"
        self.tags = "v1.0.1\nv1.0.0"
        with self.assertRaisesRegex(ValueError, "Refusing to promote"):
            self.attempt()
        self.assert_no_promotion()

    def test_changed_draft_or_already_published_release(self):
        with patch.dict(self.draft, tag_name="v1.0.1"):
            with self.assertRaisesRegex(ValueError, "original stable release draft"):
                self.attempt()
        self.failure = "draft edited"
        with self.assertRaisesRegex(ValueError, "Draft assets differ"):
            self.attempt()
        self.draft["draft"] = False
        with self.assertRaisesRegex(ValueError, "original stable release draft"):
            self.attempt()
        self.assert_no_promotion()

    def test_inconsistent_cli_binaries(self):
        self.failure = "wrong cli"
        with self.assertRaisesRegex(ValueError, "CLI binaries differ"):
            self.attempt()
        self.assert_no_promotion()

    def test_missing_extra_or_corrupt_download(self):
        self.files["extra"] = b"unexpected"
        with self.assertRaisesRegex(ValueError, "14 signed"):
            self.attempt()
        del self.files["extra"]
        del self.files["SHA512SUMS.asc"]
        with self.assertRaisesRegex(ValueError, "14 signed"):
            self.attempt()
        self.files["SHA512SUMS.asc"] = b"changed"
        with self.assertRaisesRegex(ValueError, "Downloaded files differ"):
            self.attempt()
        self.assert_no_promotion()

    def test_failed_checks_leave_draft_untouched(self):
        for command in (".github/scripts/verify-release-source.sh", ".github/scripts/verify-release-assets.sh",
                        "attestation", "https://cyclonedx.org/bom"):
            with self.subTest(command=command):
                self.failure = command
                with self.assertRaises(subprocess.CalledProcessError):
                    self.attempt()
                self.assert_no_promotion()


if __name__ == "__main__":
    unittest.main()
