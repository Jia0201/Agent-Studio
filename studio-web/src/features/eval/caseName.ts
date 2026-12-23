export const inputKey = (text: string) => text.trim().replace(/\s+/g, ' ');
export const shortName = (text: string) => Array.from(inputKey(text)).slice(0, 48).join('');

// Expand an auto-generated prefix only when we have the input from the same revision.
export function displayCaseName(name: string, input?: string) {
  return input && name === shortName(input) ? inputKey(input) : name;
}
