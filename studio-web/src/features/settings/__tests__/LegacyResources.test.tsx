import {test,expect} from 'vitest';
import {readFileSync} from 'node:fs';
import {parametersSchema,providerSchema,credentialSchema,deploymentSchema,parameterSettingsSchema,promptTemplateSchema} from '@agent-studio/contracts/legacy';
const cases=JSON.parse(readFileSync(new URL('../../../../../studio-contracts/fixtures/legacy-resource-inputs.json',import.meta.url),'utf8')) as {schema:string;name:string;valid:boolean;input:unknown}[];
const validators={parameters:parametersSchema,provider:providerSchema,credential:credentialSchema,deployment:deploymentSchema,'parameter-settings':parameterSettingsSchema,prompt:promptTemplateSchema};
for(const sample of cases)test(`TypeScript shares Java resource fixture: ${sample.name}`,()=>{
 expect(validators[sample.schema as keyof typeof validators].safeParse(sample.input).success).toBe(sample.valid);
});
