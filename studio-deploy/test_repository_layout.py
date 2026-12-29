"""Guard the Maven reactor, Docker build inputs and private file boundaries."""

from pathlib import Path
import subprocess
import unittest

from check_backend_layout import MODULES

ROOT = Path(__file__).resolve().parents[1]


class RepositoryLayoutTest(unittest.TestCase):
    @unittest.skipUnless((ROOT / ".git").exists(), "requires a Git checkout")
    def test_local_directories_are_untracked(self):
        tracked = subprocess.check_output(
            ["git", "ls-files", "-z", "--", ":(glob)**/output/**", ":(glob)**/.local/**"],
            cwd=ROOT,
        )
        self.assertEqual(tracked.count(b"\0"), 0, "Local files must not enter the Git index")

    @unittest.skipUnless((ROOT / ".git").exists(), "requires a Git checkout")
    def test_local_directories_have_no_archive_exceptions(self):
        paths = [
            "output/README.md",
            "output/archive/2026-12-12/manifest.tsv",
            "output/runs/test.log",
            ".local/config.json",
            "studio-platform-java/output/report.xml",
            "studio-platform-java/.local/config.json",
        ]
        ignored = subprocess.check_output(
            ["git", "check-ignore", "--no-index", "--stdin"],
            cwd=ROOT, input="\n".join(paths) + "\n", text=True,
        )
        self.assertCountEqual(ignored.splitlines(), paths)

    def test_backend_modules_are_in_the_default_reactor(self):
        for module in (
            "studio-agent-java",
            "studio-platform-java",
            "studio-mcp",
            "studio-contracts",
            "studio-eval-java",
            "studio-knowledge-java",
        ):
            self.assertIn(module, MODULES)

    def test_reactor_images_stage_every_module_pom_before_build(self):
        for service in ("studio-platform-java", "studio-mcp", "studio-eval-java", "studio-knowledge-java",
                        "studio-observability"):
            with self.subTest(service=service):
                dockerfile = (ROOT / service / "Dockerfile").read_text(encoding="utf-8")
                inputs, build, _ = dockerfile.partition(f"-pl {service} -am")
                self.assertTrue(build, "Use the root reactor to build the selected service")
                self.assertIn("COPY pom.xml ./", inputs)
                for module in MODULES:
                    self.assertIn(f"COPY {module}/pom.xml {module}/pom.xml", inputs)

    def test_knowledge_service_uses_private_network_and_shared_port(self):
        deploy = ROOT / "studio-deploy"
        self.assertEqual((deploy / "application.yaml").read_text().count("STUDIO_KNOWLEDGE_PORT:"), 1)
        for service in ("studio-platform-java", "studio-knowledge-java"):
            app = (ROOT / service / "src/main/resources/application.yaml").read_text()
            self.assertIn("classpath:/studio-deploy/application.yaml", app)
            self.assertNotIn("\nSTUDIO_KNOWLEDGE_PORT:", app)
        compose = (deploy / "compose.yaml").read_text()
        block = compose.split("\n  knowledge:\n", 1)[1].split("\n  runtime:", 1)[0]
        self.assertIn("network_mode: service:platform", block)
        self.assertIn("STUDIO_PLATFORM_RESOURCE_URL: *platform", block)
        self.assertIn("STUDIO_KNOWLEDGE_BIND: 127.0.0.1", block)
        self.assertEqual(compose.count("STUDIO_KNOWLEDGE_PORT:"), 2)
        self.assertNotIn("ports:", block)
        self.assertNotIn("STUDIO_MODEL_GATEWAY_TOKEN", block)
        self.assertNotIn("STUDIO_KNOWLEDGE_SERVICE_TOKEN", compose)
        inputs = (ROOT / "studio-knowledge-java/Dockerfile").read_text()
        self.assertIn("COPY studio-deploy/application.yaml studio-deploy/application.yaml", inputs)
        self.assertNotIn("studio-platform-java/src", inputs)
        self.assertIn("! -name '*-fixtures.jar'", inputs)
        self.assertIn("! -name '*-tests.jar'", inputs)
        self.assertIn("COPY --from=build /workspace/studio-knowledge.jar ", inputs)

    def test_local_launchers_build_the_same_knowledge_service(self):
        for name in ("dev", "dev.cmd"):
            script = (ROOT / name).read_text(encoding="utf-8")
            for command in ("platform", "start"):
                with self.subTest(script=name, command=command):
                    marker = command + ")" if name == "dev" else f'=="{command}"'
                    build = next(line for line in script.splitlines() if marker in line)
                    self.assertIn(",studio-knowledge-java", build)
                    self.assertEqual(",studio-agent-java" in build, command == "start")
        self.assertIn("!studio-knowledge-java/src/main/**", (ROOT / ".dockerignore").read_text())

    def test_live_sources_do_not_depend_on_archived_code(self):
        for module in (*MODULES, "studio-observability"):
            self.assertTrue((ROOT / module / "pom.xml").is_file())
            for path in (ROOT / module / "src").rglob("*.java"):
                self.assertNotIn("output/archive/", path.read_text(encoding="utf-8"), str(path))

    def test_shared_evaluation_defaults_ship_with_both_boot_applications(self):
        shared = (ROOT / "studio-deploy/application.yaml").read_text()
        for key in ("STUDIO_EVAL_PORT", "STUDIO_EVAL_MAX_REQUEST_BYTES"):
            self.assertEqual(shared.count(key + ":"), 1)
        for service in ("studio-eval-java", "studio-platform-java"):
            app = (ROOT / service / "src/main/resources/application.yaml").read_text()
            self.assertIn("classpath:/studio-deploy/application.yaml", app)
            self.assertNotIn("STUDIO_EVAL_PORT:", app)
            self.assertNotIn("STUDIO_EVAL_MAX_REQUEST_BYTES:", app)
            dockerfile = (ROOT / service / "Dockerfile").read_text()
            self.assertIn("COPY studio-deploy/application.yaml studio-deploy/application.yaml", dockerfile)
            self.assertNotIn("COPY studio-deploy ", dockerfile)
