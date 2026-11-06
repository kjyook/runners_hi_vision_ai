import eslint from "@eslint/js";
import { defineConfig, globalIgnores } from "eslint/config";
import tseslint from "typescript-eslint";

export default defineConfig([
  globalIgnores([".next/**", "dist/**", "next-env.d.ts", "src/capture/model-vendor/**/*.mjs"]),
  eslint.configs.recommended,
  {
    files: ["**/*.{ts,tsx}"],
    extends: [tseslint.configs.recommended],
    languageOptions: {
      globals: { process: "readonly", URL: "readonly", AbortSignal: "readonly", fetch: "readonly" },
    },
  },
]);
