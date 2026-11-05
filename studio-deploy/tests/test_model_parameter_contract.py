"""Shared parameter cases; no AgentScope imports, services, credentials or network."""
import json
from pathlib import Path
import subprocess
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'studio/apps/agent-runtime/src'))
from ai_studio_agent_runtime.model_parameters import validate_model_parameters
from ai_studio_agent_runtime.model_parameter_keys import PARAMETERS


class ModelParameterContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.fixture = json.loads((ROOT / 'studio-contracts/fixtures/agent-model-parameters.json').read_text())

    def test_generated_sources_and_schema_match_fixture(self):
        subprocess.run([sys.executable, str(ROOT / 'studio-contracts/generate_model_parameter_keys.py'),
                        '--check'], check=True)

    def test_shared_adapter_cases(self):
        for sample in self.fixture['adapterCases']:
            with self.subTest(name=sample['name']):
                if sample['valid']:
                    validate_model_parameters(sample['adapter'], sample['parameters'])
                else:
                    with self.assertRaises(ValueError) as raised:
                        validate_model_parameters(sample['adapter'], sample['parameters'])
                    if 'error' in sample:
                        self.assertEqual(sample['error'], str(raised.exception))

    def test_each_adapter_checks_every_parameter(self):
        for adapter, spec in self.fixture['adapters'].items():
            self.assertEqual(set(spec['parameters']), PARAMETERS[adapter])
            for key, value in self.fixture['parameterValues'].items():
                parameters = {'max_tokens': 4096} if adapter == 'anthropic' else {}
                parameters[key] = value
                with self.subTest(adapter=adapter, key=key):
                    if key in spec['parameters']:
                        validate_model_parameters(adapter, parameters)
                    else:
                        with self.assertRaises(ValueError):
                            validate_model_parameters(adapter, parameters)
            with self.assertRaises(ValueError):
                validate_model_parameters(adapter, {'api_key': 'never'})
