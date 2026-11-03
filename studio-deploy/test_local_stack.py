"""No services or databases are started by these launcher safety tests."""
import tempfile
import pathlib
import unittest
import local_stack

class ArtifactTest(unittest.TestCase):
    def test_build_cannot_overwrite_running_artifact(self):
        with tempfile.TemporaryDirectory() as tmp:
            before=local_stack.STATE
            try:
                local_stack.STATE=pathlib.Path(tmp)
                source=pathlib.Path(tmp)/'platform.jar';source.write_bytes(b'build-one')
                running=pathlib.Path(local_stack.pinned_artifact(source))
                source.write_bytes(b'build-two')
                next_build=pathlib.Path(local_stack.pinned_artifact(source))
                self.assertNotEqual(running,next_build)
                self.assertEqual(running.read_bytes(),b'build-one')
                self.assertEqual(next_build.read_bytes(),b'build-two')
                next_build.write_bytes(b'corrupt')
                with self.assertRaises(RuntimeError):local_stack.pinned_artifact(source)
            finally:local_stack.STATE=before

if __name__=='__main__':unittest.main()
