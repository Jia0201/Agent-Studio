// Executed with Node's --experimental-strip-types: use the real shared TypeScript implementation.
import {readFileSync} from 'node:fs';
import {agentTestSuiteSchema,startAgentTestBatchSchema,evaluateAgentCase} from '../../typescript/legacy/agent/testing.ts';
const fixture=JSON.parse(readFileSync(new URL('../../fixtures/legacy-agent-testing.json',import.meta.url)));
const schemas={suite:agentTestSuiteSchema,batch:startAgentTestBatchSchema};
const validation=fixture.validationCases.map(sample=>({name:sample.name,valid:schemas[sample.schema].safeParse(sample.input).success}));
const evaluation=fixture.evaluationCases.map(sample=>({name:sample.name,result:evaluateAgentCase(sample.test,sample.run,sample.tools)}));
process.stdout.write(JSON.stringify({validation,evaluation}));
