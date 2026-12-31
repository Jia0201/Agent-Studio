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
    def test_worker_inventory_reuses_reviewed_runtime_licenses(self) -> None:
        base, outputs, _ = release.catalog()
        libraries, modules, _ = release.catalog(include_worker=True)
        self.assertNotIn(release.WORKER, outputs)
        self.assertEqual(base, {name: libraries[name] for name in base})
        worker = modules[release.WORKER]
        self.assertTrue({release.AGENT_JAR, "studio-contracts-0.1.0.jar"} <= worker)
        self.assertIn("mcp-0.17.2.jar", worker)
        self.assertNotIn("mcp-2.0.0.jar", worker)
        self.assertIn("mcp-2.0.0.jar", outputs[release.AGENT])
        docker = (release.WORKER_DIR / "Dockerfile").read_text(encoding="utf-8")
        self.assertIn("COPY java-notices.zip ./notices/java-notices.zip", docker)
        access = docker.index("RUN chmod -R a+rX,go-w worker.jar lib notices")
        self.assertLess(docker.rindex("COPY "), access)
        self.assertLess(access, docker.index("USER 10001:10001"))

    def test_worker_image_checks_worker_gateway_and_reviewed_jars(self) -> None:
        worker = "studio-session-probe"
        agent = release.AGENT
        internal = agent + "-0.1.0.jar"
        name = "demo.jar"
        data = jar({"META-INF/NOTICE": b"attribution"})
        lib = release.Library(name, sha256(data).hexdigest(), ("Apache-2.0",))
        catalog = {name: lib}, {worker: {name, internal}}, {}
        with tempfile.TemporaryDirectory() as folder, patch.object(release, "catalog", return_value=catalog):
            targets = {m: Path(folder, m) for m in (worker, agent)}
            image = targets[worker] / "image"
            libs = image / "lib"
            libs.mkdir(parents=True)
            targets[agent].mkdir()
            (targets[agent] / internal).write_bytes(b"gateway")
            (libs / internal).write_bytes(b"gateway")
            (libs / name).write_bytes(data)
            (image / "worker.jar").write_bytes(jar({}))
            buffer = BytesIO()
            with ZipFile(buffer, "w") as out:
                self.assertEqual(release.assemble(targets, out, worker), (1, 1, 0))
            with ZipFile(buffer) as result:
                self.assertIn("worker.jar", result.read("applications.tsv").decode())
                self.assertIn(worker, result.read("java.tsv").decode())
            (libs / internal).write_bytes(b"stale")
            with ZipFile(BytesIO(), "w") as out, self.assertRaisesRegex(ValueError, "stale internal"):
                release.assemble(targets, out, worker)
            (libs / "other.jar").touch()
            with ZipFile(BytesIO(), "w") as out, self.assertRaisesRegex(ValueError, "changed JAR set"):
                release.assemble(targets, out, worker)

    def test_individual_service_uses_its_artifact_and_matching_internal_dependencies(self) -> None:
        service = "studio-platform-java"
        internal = "studio-contracts-0.1.0.jar"
        name = "demo.jar"
        data = jar({"META-INF/NOTICE": b"attribution"})
        lib = release.Library(name, sha256(data).hexdigest(), ("Apache-2.0",))
        unused = release.Library("other.jar", "f" * 64, ("Apache-2.0",))
        catalog = ({name: lib, "other.jar": unused},
                   {service: {name, internal}, release.AGENT: {"other.jar"}}, {})
        with tempfile.TemporaryDirectory() as folder, patch.object(release, "catalog", return_value=catalog):
            targets = {m: Path(folder, m) for m in (service, "studio-contracts")}
            for target in targets.values():
                target.mkdir()
            contract = targets["studio-contracts"] / internal
            contract.write_bytes(b"current")
            app = targets[service] / f"{service}-0.1.0.jar"
            app.write_bytes(jar({"BOOT-INF/lib/" + name: data, "BOOT-INF/lib/" + internal: b"current"}))
            buffer = BytesIO()
            with ZipFile(buffer, "w") as out:
                self.assertEqual(release.assemble(targets, out, service), (1, 1, 0))
            with ZipFile(buffer) as result:
                self.assertEqual(result.read("embedded/demo.jar/META-INF/NOTICE"), b"attribution")
                self.assertNotIn("other.jar", result.read("java.tsv").decode())
                self.assertIn(release.digest(app), result.read("applications.tsv").decode())
            contract.write_bytes(b"stale")
            with ZipFile(BytesIO(), "w") as out, self.assertRaisesRegex(ValueError, "stale internal"):
                release.assemble(targets, out, service)

    def test_java_image_notice_inputs_match_the_release_manifest(self) -> None:
        _, expected, _ = release.catalog()
        context = (release.ROOT / ".dockerignore").read_text(encoding="utf-8").splitlines()
        for pattern in ("!LICENSE", "!NOTICE", "!THIRD_PARTY_NOTICES.md", "!studio-deploy/release_java.py",
                        "!studio-deploy/notices/*.tsv", "!studio-deploy/notices/licenses/*.txt",
                        "!studio-agent-java/distribution/*.tsv", "!studio-agent-java/distribution/licenses/*.txt"):
            self.assertIn(pattern, context)
        for service in release.BOOT:
            with self.subTest(service=service):
                docker = (release.ROOT / service / "Dockerfile").read_text(encoding="utf-8")
                stage, runtime = docker.split(" AS java-notices\n")[1].split("\nFROM ", 1)
                self.assertIn("COPY LICENSE NOTICE THIRD_PARTY_NOTICES.md ./", stage)
                self.assertIn(f" --service {service} --output output/java-notices.zip", stage)
                app, = [line.split()[2] for line in runtime.splitlines() if line.startswith("COPY --from=build ")]
                self.assertIn(f"COPY --from=build {app} ./{service}/target/{service}-0.1.0.jar", stage)
                self.assertIn("COPY --from=java-notices /review/output/java-notices.zip ", runtime)
                for name in expected[service] & release.INTERNAL:
                    module = name.removesuffix("-0.1.0.jar")
                    self.assertIn(f"/{module}/target/{name} ./{module}/target/", stage)
                    if module == "studio-contracts":
                        self.assertIn("COPY studio-deploy/application.yaml studio-deploy/application.yaml",
                                      docker.split("RUN --mount=", 1)[0])

    def test_runtime_licenses_are_self_contained_and_match_the_combined_archive(self) -> None:
        libraries, _, _ = release.catalog()
        materials = release.materials(release.RUNTIME)
        rows = release.table(release.RUNTIME / "java.tsv", "maven_path sha256 license")
        for row in rows:
            with self.subTest(path=row["maven_path"]):
                lib = libraries[Path(row["maven_path"]).name]
                self.assertEqual(",".join(lib.texts), row["license"])
                for ref in lib.texts:
                    if ref != "Apache-2.0" and not ref.startswith("jar:"):
                        self.assertIn(ref + ".txt", materials)
        # This dependency contains Unicode's ucd/extracted/DerivedJoiningType.txt.
        self.assertIn("icu", libraries["json-schema-validator-2.0.4.jar"].texts)
        self.assertIn("icu.txt", materials)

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

    def test_filter_java_classes_named_after_notices(self) -> None:
        data = jar({"META-INF/LICENSE.md": b"license", "example/Notice.class": b"bytecode",
                    "example/License.class": b"bytecode", "example/LICENSE.class": b"bytecode"})
        lib = release.Library("example.jar", sha256(data).hexdigest(), ("jar:META-INF/LICENSE.md",))
        self.assertEqual({"META-INF/LICENSE.md": b"license"}, release.embedded(lib, data))
        data = jar({"META-INF/NOTICE": b"\0binary"})
        lib = release.Library("example.jar", sha256(data).hexdigest(), ("Apache-2.0",))
        with self.assertRaisesRegex(ValueError, "binary notice"):
            release.embedded(lib, data)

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
                self.assertEqual(result.read("NOTICE"), (release.ROOT / "NOTICE").read_bytes())
                self.assertEqual(result.read("THIRD_PARTY_NOTICES.md"),
                                 (release.ROOT / "THIRD_PARTY_NOTICES.md").read_bytes())
            app.write_bytes(jar({"BOOT-INF/lib/" + name: b"changed"}))
            with ZipFile(BytesIO(), "w") as output, self.assertRaisesRegex(ValueError, "shared JAR"):
                release.assemble(targets, output)


if __name__ == "__main__":
    unittest.main()
