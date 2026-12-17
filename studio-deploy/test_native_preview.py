"""Offline tests of the native preview bootstrap. No live identities, JDBC or HTTP."""
import io
import json
import os
import secrets
import stat
import tempfile
import unittest
from contextlib import nullcontext, redirect_stdout
from pathlib import Path
from unittest.mock import Mock, call, patch

import native_preview as native
from preview_environment import component_environment
from preview_runtime import runtime_environment
from run_backend import NATIVE_FILE, NATIVE_KEYS, NATIVE_RESOURCE


class NativePreviewTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.state = Path(directory.name)
        self.identity = {k: secrets.token_urlsafe(48) for k in (
            'bootstrapPassword', 'jwt', 'vault', 'internal', 'mcpPlatformToken', 'modelResourceToken')}
        self.lease = {k: secrets.token_urlsafe(48) for k in ('runtimeAgentScopeToken', 'nativeResourceToken')}
        self.admin = {'userId': 'provisioner', 'token': secrets.token_urlsafe(48)}
        self.user = {'userId': 'worker', 'token': self.lease['runtimeAgentScopeToken']}
        self.db = {'mysqlUrl': 'jdbc:mysql://localhost/agent_studio_test',
                   'postgresUrl': 'jdbc:postgresql://localhost/agent_studio_v2_test',
                   'mysqlUser': 'fixture', 'mysqlPassword': secrets.token_urlsafe(48),
                   'postgresUser': 'fixture', 'postgresPassword': secrets.token_urlsafe(48)}
        self.ns = {'name': native.CONTROLLED, 'displayName': 'Agent Studio', 'kind': 'shared',
                   'owner': self.admin['userId'], 'tenant': 'default', 'archived': False,
                   'version': 4, 'members': {'other': ['viewer']}}
        self.path = '/api/v1/namespaces/' + native.CONTROLLED
        self.opener = Mock()
        self.opener.open.side_effect = AssertionError('Unexpected HTTP')
        for guard in (patch('urllib.request.build_opener', return_value=self.opener),
                      patch('subprocess.run', side_effect=AssertionError('Unexpected subprocess')),
                      patch.object(native, 'STATE', self.state)):
            guard.start()
            self.addCleanup(guard.stop)

    def enable(self):
        native.write_private(self.state / native.LEASE, self.lease)
        native.write_private(self.state / native.ENABLED, {'active': True})

    def component(self, name, **overrides):
        return component_environment(name, overrides, root=self.state, state=self.state,
                                     identity=self.identity, db=self.db, java_home='/jdk')

    def test_opt_in_required_and_does_not_mutate_shared_identity(self):
        native.write_private(self.state / native.LEASE, self.lease)
        self.assertIs(native.active_identity(self.state, self.identity), self.identity)
        self.assertNotIn(NATIVE_FILE, self.component('platform'))
        self.assertNotIn('STUDIO_PLATFORM_RESOURCE_TOKEN', self.component('data'))
        self.enable()
        self.assertEqual(native.active_identity(self.state, self.identity), self.identity | self.lease)
        self.assertTrue(self.identity.keys().isdisjoint(self.lease))
        for mode in ('off', 'required'):
            with self.subTest(mode=mode):
                env = self.component('platform', STUDIO_SESSION_SANDBOX_MODE=mode)
                self.assertTrue(NATIVE_KEYS.isdisjoint(env))

    def test_private_files_require_owner_only_and_no_links(self):
        for name in (native.ACCOUNT, native.LEASE, native.ENABLED):
            with self.subTest(file=name):
                path = self.state / name
                native.write_private(path, {'active': True})
                self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
                self.assertEqual(native.private_json(path), {'active': True})
                path.chmod(0o640)
                with self.assertRaises(native.SetupError):
                    native.private_json(path)
                path.chmod(0o600)
                os.link(path, path.with_suffix('.link'))
                with self.assertRaises(native.SetupError):
                    native.private_json(path)
                path.unlink()
                path.symlink_to(path.with_suffix('.link'))
                with self.assertRaises((OSError, native.SetupError)):
                    native.private_json(path)

    def test_conflicting_or_partial_leases_are_rejected(self):
        self.enable()
        with self.assertRaises(native.SetupError):
            native.active_identity(self.state, self.identity | self.lease)
        for invalid in ({}, {'runtimeAgentScopeToken': self.user['token']}, self.lease | {'extra': True}):
            native.write_private(self.state / native.LEASE, invalid)
            with self.assertRaises(native.SetupError):
                self.component('data')
        self.lease['runtimeAgentScopeToken'] = self.identity['bootstrapPassword']
        self.enable()
        for name in ('platform', 'data'):
            with self.assertRaises(ValueError):
                self.component(name)

    def test_enabled_native_identity_is_limited_to_platform_and_data(self):
        self.enable()
        old = self.state / 'official-integration.json'
        native.write_private(old, self.admin)
        platform = self.component('platform')
        data = self.component('data')
        file = Path(platform[NATIVE_FILE])
        self.assertEqual(file, self.state / native.INTEGRATION)
        self.assertEqual(native.private_json(file)['token'], self.user['token'])
        self.assertEqual(native.private_json(old), self.admin)
        self.assertEqual(platform[NATIVE_RESOURCE], self.lease['nativeResourceToken'])
        self.assertEqual(data['STUDIO_PLATFORM_RESOURCE_TOKEN'], platform[NATIVE_RESOURCE])
        self.assertTrue(NATIVE_KEYS.isdisjoint(data))
        for flag in ('STUDIO_FIXED_TEAM_ENABLED', 'STUDIO_EXECUTION_STRATEGIES_ENABLED', 'STUDIO_AGENT_NATIVE_TOOLS'):
            self.assertEqual(platform[flag], 'true')
            self.assertEqual(self.component('platform', **{flag: 'false'})[flag], 'false')
        runtime = runtime_environment({}, root=self.state, state=self.state, identity=self.identity,
                                      java_home='/jdk')
        self.assertEqual(runtime['STUDIO_PLATFORM_RESOURCE_TOKEN'], self.identity['modelResourceToken'])
        for env in (platform, data, runtime, *(self.component(name) for name in
                                              ('control', 'gateway', 'scheduler', 'mcp', 'web', 'mobile'))):
            self.assertNotIn(self.user['token'], env.values())
            self.assertNotIn(self.admin['token'], env.values())
            if env is not platform and env is not data:
                self.assertTrue(NATIVE_KEYS.isdisjoint(env))
                self.assertNotIn(platform[NATIVE_RESOURCE], env.values())

    def test_reject_admin_or_other_account_for_runtime(self):
        valid = {'username': 'synthetic', 'roles': ['user'], 'userId': 'worker', 'isAdmin': False}
        for changed in ({'isAdmin': True}, {'roles': ['operator']}, {'userId': 'other'}):
            with patch.object(native, 'call', side_effect=[self.user, valid | changed]):
                with self.assertRaises(native.SetupError):
                    native.login({'username': 'synthetic'})

    def test_lost_creation_response_keeps_pending_account_without_second_post(self):
        self.opener.open.side_effect = TimeoutError(self.admin['token'])
        with self.assertRaises(native.SetupError) as failure:
            native.account_for_sync(self.state, self.admin)
        self.assertNotIn(self.admin['token'], str(failure.exception))
        pending = native.private_json(self.state / native.ACCOUNT)
        self.assertEqual(native.account_for_sync(self.state, self.admin), pending)
        self.opener.open.assert_called_once()
        request = self.opener.open.call_args.args[0]
        self.assertEqual(request.method, 'POST')
        self.assertEqual(json.loads(request.data)['roles'], ['user'])

    def test_grant_adds_only_developer_and_preserves_other_members_with_version(self):
        members = self.ns['members'] | {'worker': ['developer']}
        updated = {'namespace': self.ns | {'members': members}}
        with patch.object(native, 'call', side_effect=[{'namespace': self.ns}, updated]) as invoke:
            native.grant(self.admin, 'worker', native.CONTROLLED)
            self.assertEqual(invoke.call_args_list, [
                call('GET', self.path, self.admin['token'], allowed=(404,)),
                call('PUT', self.path, self.admin['token'], {'version': 4, 'members': members})])
        with patch.object(native, 'call', return_value=updated) as invoke:
            native.grant(self.admin, 'worker', native.CONTROLLED)
            invoke.assert_called_once_with('GET', self.path, self.admin['token'], allowed=(404,))

    def test_grant_rejects_other_owners_archives_and_unexpected_privileges(self):
        for changed in ({'owner': 'other'}, {'kind': 'personal'}, {'tenant': 'other'},
                        {'archived': True}, {'members': {'worker': ['developer', 'admin']}}):
            with patch.object(native, 'call', return_value={'namespace': self.ns | changed}) as invoke:
                with self.assertRaises(native.SetupError):
                    native.grant(self.admin, 'worker', native.CONTROLLED)
                self.assertEqual(invoke.call_count, 1)

    def test_conflict_does_not_replay_or_replace_members(self):
        with patch.object(native, 'call', side_effect=[{'namespace': self.ns},
                                                       native.SetupError('HTTP 409')]) as invoke:
            with self.assertRaises(native.SetupError):
                native.grant(self.admin, 'worker', native.CONTROLLED)
            self.assertEqual([c.args[0] for c in invoke.call_args_list], ['GET', 'PUT'])

    def test_renew_uses_only_the_worker_and_keeps_the_callback_identity(self):
        self.enable()
        account = {'username': 'fixture', 'password': secrets.token_urlsafe(48)}
        native.write_private(self.state / native.ACCOUNT, account)
        native.write_private(self.state / 'connections.json', self.db)
        native.write_private(self.state / 'service-identity.json', self.identity)
        refreshed = self.user | {'token': secrets.token_urlsafe(48)}
        with patch.object(native, 'login', return_value=refreshed) as login, \
                patch.object(native, 'call', return_value={}) as request, redirect_stdout(io.StringIO()):
            native.provision('renew', self.state)
        login.assert_called_once_with(account)
        request.assert_called_once_with('GET', '/api/v1/agents?tenant=default&namespace='
                                        + native.CONTROLLED, refreshed['token'])
        self.assertEqual(native.private_json(self.state / native.LEASE),
                         self.lease | {'runtimeAgentScopeToken': refreshed['token']})

    def test_unverified_scope_does_not_enable_native_preview(self):
        native.write_private(self.state / 'connections.json', self.db)
        native.write_private(self.state / 'service-identity.json', self.identity)
        with patch.object(native, 'scopes', return_value={native.CONTROLLED}), \
                patch.object(native, 'provisioner', return_value=nullcontext(self.admin)), \
                patch.object(native, 'account_for_sync'), patch.object(native, 'grant'), \
                patch.object(native, 'login', return_value=self.user), \
                patch.object(native, 'call', side_effect=native.SetupError('not verified')) as request, \
                redirect_stdout(io.StringIO()), self.assertRaises(native.SetupError):
            native.provision('sync', self.state)
        request.assert_called_once()
        for name in (native.ENABLED, native.LEASE, native.INTEGRATION):
            self.assertFalse((self.state / name).exists())

    def test_sync_verifies_runtime_identity_and_revokes_only_its_bootstrap_session(self):
        native.write_private(self.state / 'connections.json', self.db)
        native.write_private(self.state / 'service-identity.json', self.identity)
        created = self.ns | {'members': {'worker': ['developer']}}
        sessions = {'items': [{'current': False, 'id': 'prior'}, {'current': True, 'id': 'setup'}]}
        output = io.StringIO()
        with patch.object(native, 'scopes', return_value={native.CONTROLLED}), \
                patch.object(native, 'login', side_effect=[self.admin, self.user]), \
                patch.object(native, 'call', side_effect=[
                    {}, None, {'namespace': created}, sessions, {}, {}]) as invoke, redirect_stdout(output):
            native.provision('sync', self.state)
        self.assertEqual(invoke.call_args_list[2], call('POST', '/api/v1/namespaces', self.admin['token'],
                         {'name': native.CONTROLLED, 'displayName': 'Agent Studio', 'members': created['members']}))
        self.assertEqual(invoke.call_args_list[-2], call('DELETE', '/api/user/login-sessions/setup', self.admin['token']))
        self.assertEqual(invoke.call_args_list[-1], call('GET', '/api/v1/agents?tenant=default&namespace='
                                                         + native.CONTROLLED, self.user['token']))
        self.assertEqual(native.active_identity(self.state, self.identity)['runtimeAgentScopeToken'],
                         self.user['token'])
        for name in (native.LEASE, native.INTEGRATION, native.ENABLED, native.ACCOUNT):
            self.assertNotIn(self.admin['token'], (self.state / name).read_text())
        for sensitive in (self.admin['token'], self.user['token'], self.identity['bootstrapPassword']):
            self.assertNotIn(sensitive, output.getvalue())


if __name__ == '__main__':
    unittest.main()
