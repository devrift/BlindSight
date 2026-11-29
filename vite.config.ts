import { defineConfig, Plugin } from 'vite';
import react from '@vitejs/plugin-react';
import fs from 'fs';
import path from 'path';

function apkMimePlugin(): Plugin {
  return {
    name: 'apk-mime-type',
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        if (req.url && (req.url.includes('.apk'))) {
          const reqFileName = req.url.split('?')[0].replace('/', '');
          let apkPath = path.resolve(process.cwd(), 'public', reqFileName);
          // The CI-refreshed build is the newest one, so it is the fallback for
          // every APK name (including the legacy versioned filename).
          if (!fs.existsSync(apkPath)) {
            apkPath = path.resolve(process.cwd(), 'public', 'BlindSight-testing.apk');
          }
          if (fs.existsSync(apkPath)) {
            const stat = fs.statSync(apkPath);
            const downloadName = reqFileName.endsWith('.apk') ? reqFileName : 'BlindSight.apk';
            res.writeHead(200, {
              'Content-Type': 'application/vnd.android.package-archive',
              'Content-Disposition': `attachment; filename="${downloadName}"`,
              'Content-Length': stat.size,
              'Cache-Control': 'no-cache'
            });
            if (req.method === 'HEAD') {
              res.end();
              return;
            }
            fs.createReadStream(apkPath).pipe(res);
            return;
          }
        }
        next();
      });
    }
  };
}

export default defineConfig({
  plugins: [react(), apkMimePlugin()],
  envPrefix: ['VITE_', 'GEMINI_'],
  build: {
    rollupOptions: {
      input: {
        main: path.resolve(process.cwd(), 'index.html'),
        // index.html is the presenting page; technical.html is the long reference
        // that used to be the front page. Without an entry here Vite does not copy
        // it to dist/ and the link 404s in production.
        technical: path.resolve(process.cwd(), 'technical.html'),
        app: path.resolve(process.cwd(), 'app.html')
      }
    }
  },
  server: {
    host: '0.0.0.0',
    port: 3000,
    strictPort: true,
    // Vite 6 rejects any Host header it does not recognise, which blocks
    // sandboxed and proxied previews. The dev server binds to every interface
    // already and serves no secrets, so accept any host.
    allowedHosts: true,
    watch: {
      ignored: ['**/build/**', '**/.gradle/**', '**/app/build/**', '**/*.apk', '**/edge_server/**', '**/*.log']
    },
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:5000',
        changeOrigin: true
      },
      '/health': {
        target: 'http://127.0.0.1:5000',
        changeOrigin: true
      },
      '/analyse': {
        target: 'http://127.0.0.1:5000',
        changeOrigin: true
      }
    }
  },
  preview: {
    host: '0.0.0.0',
    port: 3000,
    strictPort: true,
    allowedHosts: true,
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:5000',
        changeOrigin: true
      },
      '/health': {
        target: 'http://127.0.0.1:5000',
        changeOrigin: true
      },
      '/analyse': {
        target: 'http://127.0.0.1:5000',
        changeOrigin: true
      }
    }
  }
});
