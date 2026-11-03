import {readFileSync} from 'node:fs';
import {detectExperienceCards} from '../../typescript/legacy/agent/experience-cards.ts';
const cases=JSON.parse(readFileSync(new URL('../../fixtures/experience-cards.json',import.meta.url)));
process.stdout.write(JSON.stringify(cases.map(sample=>({name:sample.name,actual:detectExperienceCards(sample.text)}))));
