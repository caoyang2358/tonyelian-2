import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import App from './App';
import './styles.css';
import './system-one.css';
import './workspace.css';

const root = document.getElementById('root');
if (!root) throw new Error('页面挂载点不存在');
createRoot(root).render(<StrictMode><App /></StrictMode>);
