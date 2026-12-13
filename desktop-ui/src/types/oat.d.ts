declare module '@knadh/oat/oat.min.css';
declare module '@knadh/oat/oat.min.js';

interface OatToastOptions {
  variant?: 'info' | 'success' | 'warning' | 'danger';
  placement?: 'top-left' | 'top-center' | 'top-right' | 'bottom-left' | 'bottom-center' | 'bottom-right';
  duration?: number;
}

interface OatGlobal {
  toast: ((message: string, title?: string, options?: OatToastOptions) => HTMLElement) & {
    el: (el: HTMLElement | HTMLTemplateElement, options?: OatToastOptions) => HTMLElement | undefined;
    clear: (placement?: string) => void;
  };
}

interface Window {
  ot?: OatGlobal;
}
