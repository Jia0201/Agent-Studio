import js from '@eslint/js';
import ts from 'typescript-eslint';
// Python 虚拟环境是第三方依赖；版本化设计包是按 SHA-256 保真的只读交接资料，均非应用源码。
export default ts.config({ignores:['node_modules/**','**/.venv/**','dist/**','output/**','packages/database/migrations/**','playwright-report/**','test-results/**','docs/agent-studio/design-v0.3-20260921/**','docs/agent-studio/ui-r2-20260922/**','docs/agent-studio/handoff-20260927/**']},js.configs.recommended,...ts.configs.recommended,{files:['**/*.{ts,tsx}'],rules:{'@typescript-eslint/no-unused-vars':['error',{argsIgnorePattern:'^_',varsIgnorePattern:'^_'}]}},{files:['**/*.js'],languageOptions:{globals:{process:'readonly'}}});
