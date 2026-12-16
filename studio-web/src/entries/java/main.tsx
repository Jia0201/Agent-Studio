import { createRoot } from 'react-dom/client';
import { BrowserRouter } from 'react-router';
import { JavaApp } from './JavaApp';
import './styles.css';

createRoot(document.getElementById('root')!).render(
  <BrowserRouter basename="/java.html">
    <JavaApp />
  </BrowserRouter>
);
