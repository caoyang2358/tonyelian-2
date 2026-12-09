import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import App from './App';
import { primeDataClock } from './lib/dataClock';
import './styles.css';
import './system-one.css';
import './workspace.css';
import './features/production/production-dialog.css';
import './features/production/production-calendar.css';

const root = document.getElementById('root');
if (!root) throw new Error('页面挂载点不存在');

// 先拿「系统认为的现在」再渲染：日期控件的默认值、可选上限都依赖它，
// 晚一步拿到会让表单先摆出浏览器时钟的今天，再被静默改掉。
// 拿不到（或超时）也照样渲染，只是回到浏览器时钟。
void primeDataClock().finally(() => {
  createRoot(root).render(<StrictMode><App /></StrictMode>);
});
