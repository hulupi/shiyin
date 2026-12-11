const host = process.env.HOST || '127.0.0.1';
const trustedServer = Boolean(process.env.SHIYIN_DESKTOP_KEY ||
  (process.env.SHIYIN_GATEWAY_PREFIX && process.env.SHIYIN_SOCKET_PATH) ||
  ['127.0.0.1', '::1', 'localhost'].includes(host));

export const networkMusicCapabilities = {
  webdav: trustedServer,
  smb: trustedServer && process.platform === 'win32',
};
