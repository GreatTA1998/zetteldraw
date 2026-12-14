import { defineConfig, globalIgnores } from "eslint/config";
import nextVitals from "eslint-config-next/core-web-vitals";
import nextTs from "eslint-config-next/typescript";

const eslintConfig = defineConfig([
  ...nextVitals,
  ...nextTs,
  // Notebook state has one owner: the Boox engine behind @/engine (see ARCHITECTURE.md).
  {
    files: ["src/**/*.{ts,tsx}"],
    ignores: ["src/engine/**"],
    rules: {
      "no-restricted-imports": ["error", { patterns: [{ group: ["@/engine/*", "**/engine/*"], message: "Use the engine's public API from @/engine." }] }],
      "no-restricted-properties": ["error", { object: "navigator", property: "storage", message: "Only the engine touches OPFS." }],
    },
  },
  // Override default ignores of eslint-config-next.
  globalIgnores([
    // Default ignores of eslint-config-next:
    ".next/**",
    "out/**",
    "build/**",
    "next-env.d.ts",
    // Generated: TeaVM runtime and the Cloudflare build.
    "public/engine/**",
    ".open-next/**",
  ]),
]);

export default eslintConfig;
