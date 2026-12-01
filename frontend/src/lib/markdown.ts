import DOMPurify from 'dompurify';
import { marked } from 'marked';

marked.setOptions({
  breaks: true,
  gfm: true,
});

export function renderSafeMarkdown(source: string): string {
  if (!source) {
    return '';
  }
  const rawHtml = marked.parse(source, { async: false });
  return DOMPurify.sanitize(typeof rawHtml === 'string' ? rawHtml : '', {
    USE_PROFILES: { html: true },
  });
}
