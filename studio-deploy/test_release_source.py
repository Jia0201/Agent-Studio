"""Exercise the source release gate only in disposable Git checkouts."""

import hashlib
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
import zipfile

import release_source as release


class SourceReleaseTest(unittest.TestCase):
    def setUp(self) -> None:
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.output = self.root / "output/source.zip"
        self.video = (release.ROOT / release.VIDEO).read_bytes()
        override = patch.object(release, "ROOT", self.root)
        override.start()
        self.addCleanup(override.stop)
        self.git("init", "--quiet")
        self.write(".gitignore", b".local/\noutput/\n")
        self.write("README.md", b"reviewed\n")
        self.write("LICENSE", b"project license\n")
        self.write("NOTICE", b"original author\n")
        self.write("pom.xml", b"<project/>")
        self.write("THIRD_PARTY_NOTICES.md", f"[sample]({release.VIDEO})".encode())
        self.write(release.VIDEO, self.video)
        self.commit()

    def git(self, *args: str) -> bytes:
        return subprocess.check_output(
            ["git", "-c", "user.name=Test", "-c", "user.email=test@example.invalid", *args],
            cwd=self.root, timeout=15,
            env={**{k: os.environ[k] for k in ("PATH", "SYSTEMROOT") if k in os.environ},
                 "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1"},
        )

    def write(self, name: str, data: bytes) -> None:
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)

    def commit(self) -> None:
        self.git("add", "--all")
        self.git("commit", "--quiet", "-m", "Private commit message")

    def test_clean_tree_is_complete_repeatable_and_history_free(self) -> None:
        self.write(".local/ignored", b"local-only")
        self.write(".gitattributes", b"*.md export-ignore\n")
        self.write("run.sh", b"#!/bin/sh\n")
        self.git("config", "core.filemode", "false")
        self.git("add", "--chmod=+x", "run.sh")
        self.commit()
        head = self.git("rev-parse", "HEAD").strip()
        release.export(head.decode(), None)
        self.assertFalse(self.output.exists())
        release.export("HEAD", self.output)
        with zipfile.ZipFile(self.output) as archive:
            self.assertFalse(archive.comment)
            self.assertTrue(all(not item.comment for item in archive.infolist()))
            self.assertEqual(set(self.git("ls-files").decode().splitlines()), set(archive.namelist()))
            self.assertEqual(b"reviewed\n", archive.read("README.md"))
            self.assertEqual(b"original author\n", archive.read("NOTICE"))
            self.assertTrue(archive.getinfo("run.sh").external_attr >> 16 & 0o111)
            self.assertEqual(self.video, archive.read(release.VIDEO))
            for name in archive.namelist():
                for private in (head, b"test@example.invalid", b"local-only", b"Private commit message"):
                    self.assertNotIn(private, archive.read(name))
        digest = hashlib.sha256(self.output.read_bytes()).digest()
        with self.assertRaises(FileExistsError):
            release.export("HEAD", self.output)
        second = self.output.with_name("second.zip")
        release.export("HEAD", second)
        self.assertEqual(digest, hashlib.sha256(second.read_bytes()).digest())

    def test_untracked_staged_unstaged_and_stale_inputs_are_rejected(self) -> None:
        self.write("new.py", b"pending")
        for state in ("untracked", "staged", "unstaged"):
            with self.subTest(state=state), self.assertRaisesRegex(ValueError, "clean"):
                release.export("HEAD", self.output)
            self.assertFalse(self.output.exists())
            if state == "untracked":
                self.git("add", "new.py")
            elif state == "staged":
                self.commit()
                self.write("new.py", b"changed")
        self.commit()
        with self.assertRaisesRegex(ValueError, "HEAD"):
            release.export("HEAD~1", self.output)
        self.assertFalse(self.output.exists())

    def test_missing_license_and_changed_video_block_publication(self) -> None:
        for name in ("LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md", "README.md", "pom.xml"):
            with self.subTest(name=name):
                path = self.root / name
                original = path.read_bytes()
                path.unlink()
                self.commit()
                with self.assertRaisesRegex(ValueError, "required"):
                    release.export("HEAD", self.output)
                self.assertFalse(self.output.exists())
                self.write(name, original)
        self.write(release.VIDEO, self.video + b"appended")
        self.commit()
        with self.assertRaisesRegex(ValueError, "binary"):
            release.export("HEAD", self.output)
        self.assertFalse(self.output.exists())

    def test_committed_secret_rejected_without_exposing_value(self) -> None:
        marker = b"sk-" + b"X" * 32
        self.write("example.txt", b"first line\n" + marker)
        self.commit()
        with self.assertRaisesRegex(ValueError, "example.txt:2 provider-token") as error:
            release.export("HEAD", self.output)
        self.assertNotIn(marker.decode(), str(error.exception))
        self.assertFalse(self.output.exists())

    def test_notices_check_the_archived_license_tables_and_files(self) -> None:
        agent = "studio-agent-java/distribution"
        deploy = "studio-deploy/notices"
        tables = [f"{base}/{name}.tsv" for base in (agent, deploy) for name in ("sources", "java")]
        tables.append(f"{deploy}/services.tsv")
        notices = (self.root / "THIRD_PARTY_NOTICES.md").read_bytes()
        self.write("THIRD_PARTY_NOTICES.md", notices + "".join(f"\n[table]({p})" for p in tables).encode())
        for name in tables:
            self.write(name, b"table\n")
        for base in (agent, deploy):
            lines = ["file\tsha256\tsource"]
            for name in ("first.txt", "last.txt"):
                content = (base + name).encode()
                self.write(f"{base}/licenses/{name}", content)
                lines.append(f"{name}\t{hashlib.sha256(content).hexdigest()}\thttps://example.invalid")
            self.write(f"{base}/sources.tsv", "\n".join(lines).encode())
        self.commit()
        release.export("HEAD", None)
        for name in tables + [f"{base}/licenses/last.txt" for base in (agent, deploy)]:
            with self.subTest(name=name):
                path = self.root / name
                original = path.read_bytes()
                if name.endswith(".tsv"):
                    path.unlink()
                else:
                    path.write_bytes(b"wrong")
                self.commit()
                with self.assertRaisesRegex(ValueError, "license"):
                    release.export("HEAD", self.output)
                self.assertFalse(self.output.exists())
                self.write(name, original)

    def test_unsafe_members_and_ambiguous_names(self) -> None:
        for name in ("../outside", "/abs", "./a", "a//b", "C:/windows", "a\\b", "a:b",
                     ".GIT/config", "aux.txt", "x. /a", "x\n", ".local/config", "output/log",
                     ".ssh/config", ".env.local", "config/id_rsa", "config/credentials.json",
                     "home/someone/work", "Users/someone/work", "personal.env"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                release.check_path(name, set())
        for name in ("Readme.md", "README.md/file"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                release.check_path(name, {"readme.md"})
        self.git("update-index", "--add", "--cacheinfo", "120000",
                 self.git("rev-parse", "HEAD:README.md").decode().strip(), "link")
        self.git("commit", "--quiet", "-m", "symlink")
        self.git("checkout-index", "--", "link")
        with self.assertRaisesRegex(ValueError, "regular"):
            release.export("HEAD", self.output)
        self.assertFalse(self.output.exists())

    def test_personal_paths_and_unreviewed_binary_data(self) -> None:
        for data in (b"/Users/" + b"local-user/dev", b"/home/" + b"local-user/dev",
                     b"file:///" + b"home/local-user/dev", b"C:" + rb"\Users\local-user\dev",
                     b"C:" + rb"\\Users\\local-user\\dev", b"D:" + b"/Users/" + b"local-user/dev",
                     b"\xff", self.video, b"x" * 9000 + b"\0", b"\x01"):
            with self.assertRaises(ValueError) as error:
                release.check_content("demo.txt", data)
            self.assertNotIn("local-user", str(error.exception))
        release.check_content("demo.txt", b"/api/users/me /studio/mobile-homes/home/published")
        release.check_content("api.md", b"/roles/{roleId}/users/{userId}")


if __name__ == "__main__":
    unittest.main()
