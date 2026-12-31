import path from 'node:path';
import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';

// QA-only static entry. No app route, development HMR socket, or backend.
export default defineConfig({
    plugins: [react()],
    resolve: {
        alias: { '@': path.resolve(import.meta.dirname, 'src') },
    },
    build: {
        outDir: 'dist-ai-proposal-qa',
        rollupOptions: { input: path.resolve(import.meta.dirname, 'qa/ai-proposal.html') },
    },
    preview: { host: '127.0.0.1', port: 4183, strictPort: true },
});
