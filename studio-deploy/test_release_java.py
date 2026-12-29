"""Release checks using in-memory third-party archives and disposable builds."""
from hashlib import sha256
from io import BytesIO
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import release_java as release


def jar(entries: dict[str, bytes]) -> bytes:
    out = BytesIO()
    with ZipFile(out, "w") as archive:
        for name, payload in entries.items():
            archive.writestr(name, payload)
    return out.getvalue()


class JavaReleaseTest(unittest.TestCase):
    def test_committed_library_inputs_resolve(self) -> None:
        libraries, expected, texts = release.catalog()
        self.assertEqual(set(expected), release.BOOT | {release.AGENT})
        self.assertIn("mcp-core.txt", texts)
        self.assertIn("icu.txt", texts)
        self.assertIn("agentscope-extensions-model-openai-2.0.5.jar", expected[release.AGENT])
        self.assertIn("curvesapi-1.08.jar", expected["studio-knowledge-java"])
        self.assertIn("twelve", libraries["imageio-webp-3.12.0.jar"].texts)

    def test_reject_mismatched_libraries(self) -> None:
        for files in ([], ["b"], ["a", "a"], ["a", "b"]):
            with self.subTest(files=files), self.assertRaises(ValueError):
                release.verify_set("test", {"a"}, files)

    def test_verify_names_hashes_and_embedded_notices(self) -> None:
        for entry in ("../LICENSE", "bad\\LICENSE", "NOTICE", "LICENSE"):
            data = jar({entry: b"" if entry == "LICENSE" else b"notice"})
            lib = release.Library("a.jar", sha256(data).hexdigest(), ("jar:LICENSE",))
            with self.subTest(entry=entry), self.assertRaises(ValueError):
                release.embedded(lib, data)
        with self.assertRaisesRegex(ValueError, "digest"):
            release.embedded(lib, b"wrong")

    def test_archive_groups_equal_jars_and_rejects_drift(self) -> None:
        service = "studio-platform-java"
        agent = release.AGENT
        name = "demo.jar"
        data = jar({"LICENSE": b"license", "META-INF/NOTICE": b"attribution", "A.class": b"x"})
        lib = release.Library(name, sha256(data).hexdigest(), ("jar:LICENSE",))
        catalog = {name: lib}, {agent: {name}, service: {name}}, {}
        with tempfile.TemporaryDirectory() as folder, patch.object(release, "catalog", return_value=catalog):
            targets = {m: Path(folder, m) for m in (service, agent)}
            (targets[agent] / "runtime-libs").mkdir(parents=True)
            (targets[agent] / f"{agent}-0.1.0.jar").write_bytes(jar({}))
            (targets[agent] / "runtime-libs" / name).write_bytes(data)
            targets[service].mkdir()
            app = targets[service] / f"{service}-0.1.0.jar"
            app.write_bytes(jar({"BOOT-INF/lib/" + name: data}))
            buffer = BytesIO()
            with ZipFile(buffer, "w") as out:
                self.assertEqual(release.assemble(targets, out), (1, 2, 1))
            with ZipFile(buffer) as result:
                self.assertIn(f"{agent},{service}", result.read("java.tsv").decode())
                self.assertEqual(result.read("embedded/demo.jar/META-INF/NOTICE"), b"attribution")
                self.assertFalse(any(n.endswith(".class") for n in result.namelist()))
                self.assertEqual(result.read("THIRD_PARTY_NOTICES.md"),
                                 (release.ROOT / "THIRD_PARTY_NOTICES.md").read_bytes())
            app.write_bytes(jar({"BOOT-INF/lib/" + name: b"changed"}))
            with ZipFile(BytesIO(), "w") as output, self.assertRaisesRegex(ValueError, "shared JAR"):
                release.assemble(targets, output)


if __name__ == "__main__":
    unittest.main()
