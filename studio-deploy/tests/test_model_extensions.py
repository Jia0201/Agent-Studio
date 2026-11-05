import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

ROOT=Path(__file__).resolve().parents[2]
spec=importlib.util.spec_from_file_location('studio_local_stack',ROOT/'studio-deploy/local_stack.py')
stack=importlib.util.module_from_spec(spec);spec.loader.exec_module(stack)

class ModelExtensionBundleTest(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.directory=Path(self.temp.name);self.plugin=self.directory/'plugin.jar';(self.directory/'extensions').mkdir()
    def tearDown(self):self.temp.cleanup()
    def write(self,names=None,raw=None):
        with zipfile.ZipFile(self.plugin,'w') as archive:
            if names is not None:archive.writestr('studio-model-capabilities.json',json.dumps({'schemaVersion':1,'extensionArtifacts':names}))
            if raw is not None:archive.writestr('studio-model-capabilities.json',raw)
    def test_legacy_bundle_keeps_the_existing_openai_extension(self):
        self.write();extension=self.directory/'extensions/agentscope-extensions-model-openai-2.0.4.jar';extension.write_bytes(b'controlled fixture');self.assertEqual([extension],stack.model_extensions(self.plugin))
    def test_only_declared_files_are_selected(self):
        self.write(['one.jar','two.jar']);extensions=self.directory/'extensions';(extensions/'one.jar').write_bytes(b'one');(extensions/'two.jar').write_bytes(b'two');(extensions/'undeclared.jar').write_bytes(b'ignored');self.assertEqual(['one.jar','two.jar'],[p.name for p in stack.model_extensions(self.plugin, enable_candidate_extensions=True)])
    def test_new_descriptor_does_not_authorize_candidate_loading(self):
        self.write(['new-unapproved.jar'])
        legacy=self.directory/'extensions/agentscope-extensions-model-openai-2.0.4.jar'
        legacy.write_bytes(b'existing bundle')
        self.assertEqual([legacy],stack.model_extensions(self.plugin))
        with self.assertRaises(SystemExit):
            stack.model_extensions(self.plugin, enable_candidate_extensions=True)
    def test_missing_dependency_is_rejected_without_starting_anything(self):
        self.write(['missing.jar']);self.assertRaises(SystemExit,stack.model_extensions,self.plugin,enable_candidate_extensions=True)
    def test_paths_duplicates_wrong_types_and_oversized_descriptors_are_rejected(self):
        for names in [['../escape.jar'],['bad\\escape.jar'],['a.jar','a.jar'],[{}],['bad,extra.jar']]:
            with self.subTest(names=names):self.write(names);self.assertRaises(SystemExit,stack.model_extensions,self.plugin,enable_candidate_extensions=True)
        self.write(raw=' '*16385);self.assertRaises(SystemExit,stack.model_extensions,self.plugin,enable_candidate_extensions=True)
    def test_symlink_dependency_is_rejected(self):
        original=self.directory/'owned-fixture.jar';original.write_bytes(b'controlled fixture');(self.directory/'extensions/link.jar').symlink_to(original);self.write(['link.jar']);self.assertRaises(SystemExit,stack.model_extensions,self.plugin,enable_candidate_extensions=True)

if __name__=='__main__':unittest.main()
