import { writeFile } from 'node:fs/promises';
import { z } from 'zod';
import { frozenAgentSnapshotSchema, registerAgentExecutionSchema, finishAgentExecutionSchema } from '../packages/contracts/agent/executions';
import { authorizedAgentSnapshotSchema } from '../packages/contracts/agent/execution-wire';
const entries = { 'agent-frozen-snapshot': frozenAgentSnapshotSchema, 'agent-authorized-snapshot': authorizedAgentSnapshotSchema, 'agent-register-execution': registerAgentExecutionSchema, 'agent-finish-execution': finishAgentExecutionSchema };
for (const [name, schema] of Object.entries(entries)) await writeFile(`packages/contracts/agent/schemas/${name}.schema.json`, JSON.stringify(z.toJSONSchema(schema), null, 2) + '\n');
