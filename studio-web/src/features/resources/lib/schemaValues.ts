import type {McpJson,McpSchema} from '@agent-studio/contracts/mcp/workspace';
export const isObject=(v:unknown):v is Record<string,McpJson>=>v!==null&&typeof v==='object'&&!Array.isArray(v);
export function schemaTypes(schema:McpSchema):string[]{return Array.isArray(schema.type)?schema.type.filter((v):v is string=>typeof v==='string'):typeof schema.type==='string'?[schema.type]:[];}
export function schemaProperties(schema:McpSchema){return isObject(schema.properties)?Object.entries(schema.properties).filter((pair):pair is [string,McpSchema]=>isObject(pair[1])):[];}
/** Presence is tested separately from value: 0, false and an explicit empty string survive. */
export function validateArguments(schema:McpSchema,value:McpJson,path='$',depth=0):string[]{
 if(depth>16)return [`${path}：嵌套过深，请在后端校验`];const errors:string[]=[],types=schemaTypes(schema);if(value===null){if(types.length&&!types.includes('null'))errors.push(`${path}：不允许 null`);return errors;}
 if(types.length&&!types.some(t=>t==='object'?isObject(value):t==='array'?Array.isArray(value):t==='integer'?typeof value==='number'&&Number.isInteger(value):t==='number'?typeof value==='number'&&Number.isFinite(value):typeof value===t))return [`${path}：应为 ${types.join(' / ')}`];
 if(Array.isArray(schema.enum)&&!schema.enum.some(v=>JSON.stringify(v)===JSON.stringify(value)))errors.push(`${path}：不在允许值中`);
 if(isObject(value)){const required=Array.isArray(schema.required)?schema.required.filter((v):v is string=>typeof v==='string'):[];for(const key of required)if(!Object.hasOwn(value,key))errors.push(`${path}.${key}：必填`);for(const [key,child]of schemaProperties(schema))if(Object.hasOwn(value,key))errors.push(...validateArguments(child,value[key],`${path}.${key}`,depth+1));}
 if(Array.isArray(value)&&isObject(schema.items))value.forEach((item,i)=>errors.push(...validateArguments(schema.items as McpSchema,item,`${path}[${i}]`,depth+1)));
 return errors;
}
