const { contextBridge, ipcRenderer } = require('electron');

if (process.isMainFrame) contextBridge.exposeInMainWorld('desktop', true);
if (process.isMainFrame) contextBridge.exposeInMainWorld('desktopChooseDirectory', (defaultPath) =>
  ipcRenderer.invoke('desktop:choose-directory', defaultPath));

if (process.isMainFrame) contextBridge.exposeInMainWorld('desktopPlayback', {
  read: () => ipcRenderer.sendSync('desktop:read-playback'),
  save: (state) => ipcRenderer.sendSync('desktop:save-playback', state),
});

if (process.isMainFrame && process.platform === 'darwin') window.addEventListener('DOMContentLoaded', () => {
  const root = document.documentElement;
  const syncTheme = () => {
    ipcRenderer.send('desktop:theme', root.classList.contains('light') ? 'light' : 'dark');
  };
  new MutationObserver(syncTheme).observe(root, { attributes: true, attributeFilter: ['class'] });
  syncTheme();
});

if (process.isMainFrame && process.platform !== 'darwin') window.addEventListener('DOMContentLoaded', () => {
  const controls = document.createElement('div');
  controls.className = 'desktop-window-controls';
  for (const [action, label, iconPath] of [
    ['minimize', '最小化', 'M3 9h12'],
    ['close', '隐藏到托盘', 'M4 4l10 10M14 4 4 14'],
  ]) {
    const button = document.createElement('button');
    button.type = 'button';
    button.dataset.action = action;
    button.title = label;
    button.setAttribute('aria-label', label);
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 18 18');
    svg.setAttribute('width', '18');
    svg.setAttribute('height', '18');
    svg.setAttribute('aria-hidden', 'true');
    const path = document.createElementNS(svg.namespaceURI, 'path');
    path.setAttribute('d', iconPath);
    path.setAttribute('fill', 'none');
    path.setAttribute('stroke', 'currentColor');
    path.setAttribute('stroke-width', '1.5');
    path.setAttribute('stroke-linecap', 'round');
    svg.append(path);
    button.append(svg);
    button.addEventListener('click', () => ipcRenderer.send('desktop:window-action', action));
    controls.append(button);
  }
  document.body.prepend(controls);
});
