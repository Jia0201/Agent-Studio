import {defineConfig} from 'vitest/config';
export default defineConfig({test:{include:['src/workbench/**/*.test.tsx'],fileParallelism:false,reporters:['default',['json',{outputFile:'output/workbench-tests.json'}]]}});
