import {readFileSync} from 'node:fs';
import {experienceDraftSchema,experiencePublishSchema,experienceUnpublishSchema} from '../../typescript/experience-applications.ts';
const schemas={draft:experienceDraftSchema,publish:experiencePublishSchema,unpublish:experienceUnpublishSchema};
const samples=JSON.parse(readFileSync(new URL('../../fixtures/experience-applications.json',import.meta.url)));
process.stdout.write(JSON.stringify(samples.map(sample=>({name:sample.name,valid:schemas[sample.schema].safeParse(sample.input).success}))));
