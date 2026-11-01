#!/usr/bin/env python3
"""无第三方依赖的 G0 共用 fixture 最小验证。"""
import json
from pathlib import Path
from uuid import UUID

ROOT=Path(__file__).resolve().parent
fixture=json.loads((ROOT/'fixtures/g0-scenarios.json').read_text())
assert fixture['contractVersion']=='0.1.0'
for name in ('draftRun','publishedRun'):
    run=fixture[name]
    for key in ('runId','workspaceId','ownerUserId','sessionId','applicationVersionId','executionIdentityId'):
        UUID(run[key])
    assert run['framework']=={'name':'agentscope','version':'2.0.8','contractVersion':'0.1.0'}
assert fixture['draftRun']['applicationVersionId'] and fixture['draftRun']['releaseId'] is None
assert fixture['publishedRun']['releaseId'] and fixture['publishedRun']['deploymentId']
assert [event['eventSequence'] for event in fixture['parallelEvents']]==['1','2','3','4']
assert fixture['takeover']['newEpoch']>fixture['takeover']['oldEpoch']
assert fixture['takeover']['lateOldEpochWrite']=='rejected'
assert fixture['assetRetry']['operation']['operationId']==fixture['assetRetry']['intent']['producerOperationId']
assert fixture['assetRetry']['modelReinvoked'] is False
for schema in ('agent-event.schema.json','agent-run-start.schema.json'):
    parsed=json.loads((ROOT/'schemas'/schema).read_text())
    assert parsed['$schema'].endswith('2020-12/schema') and parsed['additionalProperties'] is False
print('G0 Python fixture validation: PASS')

