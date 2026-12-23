import { useEffect, useState } from 'react';
import { ChevronRight, Plus, Trash2 } from 'lucide-react';
import type { McpJson, McpSchema } from '@agent-studio/contracts/mcp/workspace';
import { Button, Input, Select, Textarea } from '@/shared/ui';
import { pretty } from '@/shared/api/client';
import { isObject, schemaProperties, schemaTypes } from './lib/schemaValues';

export function JsonValueEditor({
  value,
  onChange,
  onInvalid,
  label,
  readOnly = false,
  invalid = false,
}: {
  value: McpJson | undefined;
  onChange: (v: McpJson) => void;
  onInvalid: (s: string) => void;
  label: string;
  readOnly?: boolean;
  invalid?: boolean;
}) {
  const [text, setText] = useState(value === undefined ? '' : pretty(value));
  const [error, setError] = useState('');

  useEffect(() => {
    if (!error) setText(value === undefined ? '' : pretty(value));
  }, [value]);

  return (
    <div className="mcp-json-editor">
      <Textarea
        aria-label={label}
        aria-invalid={invalid || !!error || undefined}
        value={text}
        readOnly={readOnly}
        spellCheck={false}
        rows={4}
        onChange={(e) => {
          setText(e.target.value);
          try {
            const parsed = JSON.parse(e.target.value) as McpJson;
            setError('');
            onInvalid('');
            onChange(parsed);
          } catch {
            setError('JSON 格式无效');
            onInvalid(`${label}：JSON 无效`);
          }
        }}
      />
      {error && (
        <p className="mcp-field-error" role="alert">
          {error}
        </p>
      )}
    </div>
  );
}

export function SchemaForm({
  schema,
  value,
  onChange,
  onInvalid,
  fieldErrors = {},
  disabled = false,
  path = '$',
  depth = 0,
}: {
  schema: McpSchema;
  value: Record<string, McpJson>;
  onChange: (v: Record<string, McpJson>) => void;
  onInvalid: (path: string, error: string) => void;
  fieldErrors?: Record<string, string>;
  disabled?: boolean;
  path?: string;
  depth?: number;
}) {
  const required = Array.isArray(schema.required) ? schema.required : [];
  const properties = schemaProperties(schema);
  const requiredFields = properties.filter(([key]) => required.includes(key));
  const optionalFields = properties.filter(([key]) => !required.includes(key));

  const set = (key: string, next: McpJson | undefined) => {
    if (next === undefined) {
      const copy = { ...value };
      delete copy[key];
      onChange(copy);
    } else {
      onChange({ ...value, [key]: next });
    }
  };

  const renderField = (key: string, definition: McpSchema) => {
    const types = schemaTypes(definition);
    const primary = types.find((t) => t !== 'null');
    const present = Object.hasOwn(value, key);
    const isRequired = required.includes(key);
    const label = `${path}.${key}`;
    const fieldError = fieldErrors[label];
    const placeholder = Object.hasOwn(definition, 'default')
      ? `默认 ${JSON.stringify(definition.default)}`
      : undefined;

    return (
      <div key={key} className="mcp-param-field" data-invalid={!!fieldError || undefined}>
        <div className="mcp-param-head">
          <div className="mcp-param-identity">
            <code className="mcp-param-key">{key}</code>
            <span className="mcp-type-tag">{types.join(' | ') || 'any'}</span>
            {isRequired && <span className="mcp-req-tag">必填</span>}
          </div>
          <label className="mcp-inline-check">
            <input
              type="checkbox"
              aria-label={`包含 ${label}`}
              checked={present}
              disabled={disabled}
              onChange={(e) => {
                set(
                  key,
                  e.target.checked
                    ? primary === 'object'
                      ? {}
                      : primary === 'array'
                        ? []
                        : primary === 'boolean'
                          ? false
                          : primary === 'number' || primary === 'integer'
                            ? 0
                            : ''
                    : undefined,
                );
                if (!e.target.checked) onInvalid(label, '');
              }}
            />
            <span>包含</span>
          </label>
        </div>

        {typeof definition.description === 'string' && definition.description.trim() && (
          <p className="mcp-param-desc">{definition.description}</p>
        )}

        {(isRequired || present) && (
          <fieldset className="mcp-param-control" disabled={disabled}>
            {types.includes('null') && (
              <label className="mcp-inline-check mcp-null-check">
                <input
                  type="checkbox"
                  aria-label={`${label} 设为 null`}
                  checked={value[key] === null}
                  onChange={(e) => set(key, e.target.checked ? null : undefined)}
                />
                <span>null</span>
              </label>
            )}

            {value[key] !== null &&
              (Array.isArray(definition.enum) ? (
                <Select
                  aria-label={label}
                  className={fieldError ? 'is-invalid' : undefined}
                  value={present ? JSON.stringify(value[key]) : ''}
                  onValueChange={(v) => set(key, JSON.parse(v))}
                >
                  <option value="">选择值</option>
                  {definition.enum.map((v, i) => (
                    <option key={i} value={JSON.stringify(v)}>
                      {JSON.stringify(v)}
                    </option>
                  ))}
                </Select>
              ) : primary === 'object' && depth < 8 ? (
                <div className="mcp-nested-schema">
                  <SchemaForm
                    schema={definition}
                    value={isObject(value[key]) ? (value[key] as Record<string, McpJson>) : {}}
                    onChange={(next) => set(key, next)}
                    onInvalid={onInvalid}
                    fieldErrors={fieldErrors}
                    path={label}
                    depth={depth + 1}
                  />
                </div>
              ) : primary === 'boolean' ? (
                <Select
                  aria-label={label}
                  className={fieldError ? 'is-invalid' : undefined}
                  value={typeof value[key] === 'boolean' ? String(value[key]) : ''}
                  onValueChange={(v) => set(key, v === 'true')}
                >
                  <option value="">选择值</option>
                  <option value="true">true</option>
                  <option value="false">false</option>
                </Select>
              ) : primary === 'number' || primary === 'integer' ? (
                <Input
                  type="number"
                  step={primary === 'integer' ? 1 : 'any'}
                  aria-label={label}
                  aria-invalid={!!fieldError || undefined}
                  placeholder={placeholder}
                  value={typeof value[key] === 'number' ? value[key] : ''}
                  onChange={(e) => {
                    if (e.target.validity.badInput) {
                      onInvalid(label, '数值无效');
                      return;
                    }
                    onInvalid(label, '');
                    set(key, e.target.value === '' ? undefined : Number(e.target.value));
                  }}
                />
              ) : primary === 'string' ? (
                <Input
                  aria-label={label}
                  aria-invalid={!!fieldError || undefined}
                  placeholder={placeholder}
                  value={typeof value[key] === 'string' ? value[key] : ''}
                  onChange={(e) => set(key, e.target.value)}
                />
              ) : (
                <JsonValueEditor
                  label={label}
                  value={value[key]}
                  invalid={!!fieldError}
                  onChange={(next) => set(key, next)}
                  onInvalid={(error) => onInvalid(label, error)}
                />
              ))}

            {fieldError && (
              <p className="mcp-field-error" role="alert">
                {fieldError}
              </p>
            )}

            {Object.hasOwn(definition, 'examples') && (
              <details className="mcp-disclosure mcp-disclosure--compact">
                <summary>
                  <ChevronRight aria-hidden="true" />
                  <span>示例</span>
                </summary>
                <pre className="mcp-json">{pretty(definition.examples)}</pre>
              </details>
            )}
          </fieldset>
        )}
      </div>
    );
  };

  const optionalHasError = optionalFields.some(([k]) =>
    Object.keys(fieldErrors).some((p) => p === `${path}.${k}` || p.startsWith(`${path}.${k}.`) || p.startsWith(`${path}.${k}[`)),
  );

  return (
    <div className="mcp-schema-form">
      {requiredFields.map(([k, s]) => renderField(k, s))}
      {optionalFields.length > 0 && (
        <details
          className="mcp-disclosure"
          open={optionalHasError || (requiredFields.length === 0 && optionalFields.length <= 4)}
        >
          <summary>
            <ChevronRight aria-hidden="true" />
            <span>可选参数</span>
            <span className="mcp-count-pill">{optionalFields.length}</span>
          </summary>
          <div className="mcp-disclosure-body mcp-schema-form">
            {optionalFields.map(([k, s]) => renderField(k, s))}
          </div>
        </details>
      )}
      {!properties.length && (
        <JsonValueEditor
          label={`${path} JSON 参数`}
          value={value}
          invalid={!!fieldErrors[path]}
          onChange={(next) => {
            if (isObject(next)) {
              onChange(next);
              onInvalid(path, '');
            } else {
              onInvalid(path, '参数须为对象');
            }
          }}
          onInvalid={(error) => onInvalid(path, error)}
          readOnly={disabled}
        />
      )}
    </div>
  );
}

export function SchemaDefinition({
  schema,
  onChange,
  readOnly = false,
  depth = 0,
  onInvalid = () => undefined,
}: {
  schema: McpSchema;
  onChange: (v: McpSchema) => void;
  readOnly?: boolean;
  depth?: number;
  onInvalid?: (message: string) => void;
}) {
  const properties = schemaProperties(schema);
  const required = Array.isArray(schema.required) ? schema.required : [];
  const rootTypes = schemaTypes(schema);
  const update = (name: string, next: McpSchema) =>
    onChange({
      ...schema,
      properties: { ...(isObject(schema.properties) ? schema.properties : {}), [name]: next },
    });
  const [newName, setNewName] = useState('');
  const [error, setError] = useState('');

  return (
    <div className="mcp-schema-def">
      {rootTypes.length > 0 && !(rootTypes.length === 1 && rootTypes[0] === 'object') && (
        <div className="mcp-schema-root-type">
          <span>类型</span>
          <span className="mcp-type-tag">{rootTypes.join(' | ')}</span>
        </div>
      )}

      {properties.length > 0 ? (
        <div className="mcp-schema-list">
          {properties.map(([name, definition]) => (
            <div className="mcp-schema-item" key={name}>
              <div className="mcp-schema-item__head">
                <code className="mcp-param-key">{name}</code>
                <span className="mcp-type-tag">{schemaTypes(definition).join(' | ') || 'any'}</span>
                {required.includes(name) && <span className="mcp-req-tag">必填</span>}
              </div>

              {readOnly &&
                typeof definition.description === 'string' &&
                definition.description.trim() && (
                  <p className="mcp-param-desc">{definition.description}</p>
                )}

              {!readOnly && (
                <div className="mcp-schema-item__edit">
                  <div className="mcp-schema-item__controls">
                    <Select
                      aria-label={`${name} 类型`}
                      value={schemaTypes(definition).find((t) => t !== 'null') ?? 'object'}
                      onValueChange={(type) =>
                        update(name, {
                          ...definition,
                          type: schemaTypes(definition).includes('null') ? [type, 'null'] : type,
                        })
                      }
                    >
                      {['string', 'number', 'integer', 'boolean', 'object', 'array'].map((t) => (
                        <option key={t} value={t}>
                          {t}
                        </option>
                      ))}
                    </Select>
                    <label className="mcp-inline-check">
                      <input
                        type="checkbox"
                        aria-label={`${name} 必填`}
                        checked={required.includes(name)}
                        onChange={(e) =>
                          onChange({
                            ...schema,
                            required: e.target.checked
                              ? [...required, name]
                              : required.filter((v) => v !== name),
                          })
                        }
                      />
                      <span>必填</span>
                    </label>
                    <label className="mcp-inline-check">
                      <input
                        type="checkbox"
                        aria-label={`${name} 允许 null`}
                        checked={schemaTypes(definition).includes('null')}
                        onChange={(e) => {
                          const types = schemaTypes(definition).filter((t) => t !== 'null');
                          update(name, {
                            ...definition,
                            type: e.target.checked ? [...types, 'null'] : (types[0] ?? 'string'),
                          });
                        }}
                      />
                      <span>可为 null</span>
                    </label>
                    <Button
                      variant="ghost"
                      size="icon"
                      aria-label={`删除参数 ${name}`}
                      onClick={() => {
                        const next = {
                          ...(isObject(schema.properties) ? schema.properties : {}),
                        };
                        delete next[name];
                        onChange({
                          ...schema,
                          properties: next,
                          required: required.filter((v) => v !== name),
                        });
                      }}
                    >
                      <Trash2 />
                    </Button>
                  </div>
                  <Input
                    aria-label={`${name} 描述`}
                    placeholder="字段说明（可选）"
                    value={typeof definition.description === 'string' ? definition.description : ''}
                    onChange={(e) => update(name, { ...definition, description: e.target.value })}
                  />
                </div>
              )}

              {depth < 8 && schemaTypes(definition).includes('object') && (
                <details className="mcp-disclosure mcp-disclosure--compact">
                  <summary>
                    <ChevronRight aria-hidden="true" />
                    <span>对象字段</span>
                  </summary>
                  <div className="mcp-disclosure-body">
                    <SchemaDefinition
                      schema={definition}
                      readOnly={readOnly}
                      depth={depth + 1}
                      onInvalid={onInvalid}
                      onChange={(next) => update(name, next)}
                    />
                  </div>
                </details>
              )}

              {schemaTypes(definition).includes('array') && (
                <details className="mcp-disclosure mcp-disclosure--compact">
                  <summary>
                    <ChevronRight aria-hidden="true" />
                    <span>数组元素</span>
                  </summary>
                  <div className="mcp-disclosure-body">
                    {!readOnly && (
                      <Select
                        aria-label={`${name} 数组元素类型`}
                        value={
                          isObject(definition.items)
                            ? (schemaTypes(definition.items as McpSchema).find((t) => t !== 'null') ??
                              'object')
                            : 'object'
                        }
                        onValueChange={(type) =>
                          update(name, {
                            ...definition,
                            items: {
                              ...(isObject(definition.items) ? definition.items : {}),
                              type,
                            },
                          })
                        }
                      >
                        {['string', 'number', 'integer', 'boolean', 'object', 'array'].map((t) => (
                          <option key={t} value={t}>
                            {t}
                          </option>
                        ))}
                      </Select>
                    )}
                    {depth < 8 &&
                      isObject(definition.items) &&
                      schemaTypes(definition.items as McpSchema).includes('object') && (
                        <SchemaDefinition
                          readOnly={readOnly}
                          schema={definition.items as McpSchema}
                          depth={depth + 1}
                          onInvalid={onInvalid}
                          onChange={(items) => update(name, { ...definition, items })}
                        />
                      )}
                  </div>
                </details>
              )}
            </div>
          ))}
        </div>
      ) : (
        <p className="mcp-empty-note">{readOnly ? '无声明字段' : '暂无字段'}</p>
      )}

      {!readOnly && (
        <div className="mcp-add-field-row">
          <Input
            aria-label="新增字段名称"
            aria-invalid={!!error || undefined}
            placeholder="新字段名"
            value={newName}
            onChange={(e) => {
              setNewName(e.target.value);
              if (error) setError('');
            }}
            onKeyDown={(e) => {
              if (e.key === 'Enter') {
                e.preventDefault();
                if (
                  !newName.trim() ||
                  Object.hasOwn(isObject(schema.properties) ? schema.properties : {}, newName)
                ) {
                  setError('字段名为空或重复');
                  return;
                }
                update(newName.trim(), { type: 'string' });
                setNewName('');
                setError('');
              }
            }}
          />
          <Button
            size="sm"
            onClick={() => {
              if (
                !newName.trim() ||
                Object.hasOwn(isObject(schema.properties) ? schema.properties : {}, newName)
              ) {
                setError('字段名为空或重复');
                return;
              }
              update(newName.trim(), { type: 'string' });
              setNewName('');
              setError('');
            }}
          >
            <Plus />
            添加字段
          </Button>
        </div>
      )}

      {error && (
        <p role="alert" className="mcp-field-error">
          {error}
        </p>
      )}

      <details className="mcp-disclosure mcp-disclosure--compact">
        <summary>
          <ChevronRight aria-hidden="true" />
          <span>JSON Schema</span>
        </summary>
        <div className="mcp-disclosure-body">
          <JsonValueEditor
            label="JSON Schema 原文"
            value={schema}
            readOnly={readOnly || depth > 0}
            onChange={(value) => {
              if (isObject(value)) {
                onChange(value);
                onInvalid('');
              } else {
                setError('Schema 必须为对象');
                onInvalid('Schema 必须为对象');
              }
            }}
            onInvalid={(message) => {
              setError(message);
              onInvalid(message);
            }}
          />
        </div>
      </details>
    </div>
  );
}
