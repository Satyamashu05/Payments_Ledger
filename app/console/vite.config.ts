import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// "npm run dev" serves the console on :5173 and forwards API calls to a ledger running on :8081
// (docker compose up, or a port-forward). "npm run build" writes dist/, which the Dockerfile copies
// into the API's static resources, so the console and the API share one origin in production.
const api = 'http://localhost:8081';

export default defineConfig({
  plugins: [react()],
  server: {
    proxy: { '/v1': api, '/admin': api, '/version': api },
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
  },
});
