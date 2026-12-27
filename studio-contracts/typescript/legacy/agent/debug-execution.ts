import { z } from 'zod';

// Optional private extension to agent-event/0.1.0. Keep historical payloads open.
const text = z.string().max(16_000).optional();
const truncated = z.literal(true).optional();
const populated = (value: object) => Object.keys(value).length > 0;
const model = z.strictObject({
  model: text, modelTruncated: truncated, request: text, requestTruncated: truncated,
  response: text, responseTruncated: truncated,
}).refine(populated);
const input = z.strictObject({ input: text, inputTruncated: truncated }).refine(populated);
const output = z.strictObject({ output: text, outputTruncated: truncated }).refine(populated);

export const debugDetailsSchema = z.union([model, input, output]);
export type DebugDetails = z.infer<typeof debugDetailsSchema>;

export function readDebugDetails(eventType: string, details: unknown): DebugDetails | undefined {
  switch (eventType) {
    case 'model.call.completed': return model.safeParse(details).data;
    case 'agent.instance.started':
    case 'tool.call': return input.safeParse(details).data;
    case 'agent.instance.completed':
    case 'tool.result': return output.safeParse(details).data;
    default: return undefined;
  }
}
