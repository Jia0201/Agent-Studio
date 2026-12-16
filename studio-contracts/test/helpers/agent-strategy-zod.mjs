import {readFileSync} from 'node:fs';
import {agentExecutionSchema} from '../../typescript/legacy/agent/strategy.ts';
const {base, cases} = JSON.parse(readFileSync(new URL('../../fixtures/agent-strategy.json',import.meta.url)));
process.stdout.write(JSON.stringify(cases.map(({patch}) => agentExecutionSchema.safeParse({...base,...patch}).success)));
