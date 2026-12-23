import type { ModelBrand } from '../modelBrand';
import anthropic from './model-icons/claude-color.svg';
import deepseek from './model-icons/deepseek-color.svg';
import doubao from './model-icons/doubao-color.svg';
import google from './model-icons/gemini-color.svg';
import kimi from './model-icons/kimi-color.svg';
import minimax from './model-icons/minimax-color.svg';
import openai from './model-icons/openai.svg';
import qwen from './model-icons/qwen-color.svg';
import xiaomi from './model-icons/xiaomimimo.svg';
import glm from './model-icons/zhipu-color.svg';

const icons = { anthropic, deepseek, doubao, google, kimi, minimax, openai, qwen, xiaomi, glm };

export function ModelBrandIcon({ brand }: { brand: ModelBrand }) {
  return (
    <span className="model-card-icon" data-brand={brand} aria-hidden="true">
      {brand === 'generic' ? (
        <svg viewBox="0 0 24 24" fill="none">
          <path d="m3 16 8 4a2.3 2.3 0 0 0 2 0l8-4" stroke="#16b8ac" strokeWidth="2.5" strokeLinecap="round" />
          <path d="m3 12 8 4a2.3 2.3 0 0 0 2 0l8-4" stroke="#4899f5" strokeWidth="2.5" strokeLinecap="round" />
          <path d="M10.9 2.7a2.5 2.5 0 0 1 2.2 0L21 6.6a1.35 1.35 0 0 1 0 2.4l-7.9 3.9a2.5 2.5 0 0 1-2.2 0L3 9a1.35 1.35 0 0 1 0-2.4Z" fill="#7565eb" />
        </svg>
      ) : <img src={icons[brand]} alt="" />}
    </span>
  );
}
