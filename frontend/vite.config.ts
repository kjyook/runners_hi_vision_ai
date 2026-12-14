import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

export default defineConfig({
  plugins: [react()],
  // Linked workspace contracts are CommonJS; dev must pre-bundle them into ESM.
  // Production builds already apply Vite 8 / Rolldown's CommonJS conversion.
  optimizeDeps: { include: ["@runners-high/contracts"] },
  server: {
    host: "127.0.0.1", port: 39730, strictPort: true,
    proxy: { "/api": { target: "http://127.0.0.1:39731", changeOrigin: false } },
  },
  preview: { host: "127.0.0.1", port: 39730, strictPort: true },
  build: { outDir: "dist", emptyOutDir: true },
});
