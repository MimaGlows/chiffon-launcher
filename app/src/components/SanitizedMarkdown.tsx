import type { MouseEvent } from "react";
import Markdown, { type Components } from "react-markdown";
import rehypeSanitize from "rehype-sanitize";
import remarkGfm from "remark-gfm";
import { openExternalUrl } from "../lib/tauriApi";

type SanitizeSchema = NonNullable<Parameters<typeof rehypeSanitize>[0]>;

/**
 * Strict Markdown sanitization whitelist for untrusted remote announcements and legal docs.
 * - Explicitly permits only safe typographic/structural tags.
 * - Explicitly forbids `img`, `svg`, `iframe`, `video`, `audio`, `script`, `style`, `form`, `input`.
 * - Restricts `href` protocol strictly to `https`.
 * - Never combined with `rehype-raw`.
 */
export const STAGE_MARKDOWN_SANITIZE_SCHEMA: SanitizeSchema = {
  tagNames: [
    "p",
    "br",
    "h1",
    "h2",
    "h3",
    "h4",
    "h5",
    "h6",
    "strong",
    "b",
    "em",
    "i",
    "del",
    "s",
    "code",
    "pre",
    "blockquote",
    "ul",
    "ol",
    "li",
    "hr",
    "a",
    "table",
    "thead",
    "tbody",
    "tr",
    "th",
    "td",
  ],
  attributes: {
    a: ["href", "title"],
    code: ["className"],
    th: ["align"],
    td: ["align"],
    "*": [],
  },
  protocols: {
    href: ["https"],
  },
  strip: [
    "script",
    "style",
    "img",
    "svg",
    "iframe",
    "video",
    "audio",
    "form",
    "input",
    "button",
    "object",
    "embed",
  ],
  clobberPrefix: "md-",
};

function isSafeHttpsHref(href: string | undefined): href is string {
  return typeof href === "string" && /^https:\/\/\S+$/i.test(href.trim());
}

const markdownComponents: Components = {
  a: ({ href, title, children }) => {
    const cleanHref = href?.trim();
    if (!isSafeHttpsHref(cleanHref)) {
      return <span className="text-zinc-300">{children}</span>;
    }
    const handleClick = (e: MouseEvent<HTMLAnchorElement>) => {
      e.preventDefault();
      void openExternalUrl(cleanHref).catch(() => {
        // Rust guard rejects invalid URLs; swallow click rejection cleanly.
      });
    };
    return (
      <a
        href={cleanHref}
        title={title ? `${title} — ${cleanHref}` : cleanHref}
        rel="noopener noreferrer"
        onClick={handleClick}
        className="underline decoration-zinc-500/70 underline-offset-2 transition-colors hover:decoration-current"
        style={{ color: "var(--stage-accent, #4F8EF7)" }}
      >
        {children}
      </a>
    );
  },
  img: () => null,
  h1: ({ children }) => (
    <h1 className="mt-3 mb-1.5 text-base font-semibold tracking-tight text-zinc-100 first:mt-0">
      {children}
    </h1>
  ),
  h2: ({ children }) => (
    <h2 className="mt-3 mb-1.5 text-sm font-semibold tracking-tight text-zinc-100 first:mt-0">
      {children}
    </h2>
  ),
  h3: ({ children }) => (
    <h3 className="mt-2.5 mb-1 text-[13px] font-semibold text-zinc-200 first:mt-0">
      {children}
    </h3>
  ),
  h4: ({ children }) => (
    <h4 className="mt-2 mb-1 text-xs font-semibold text-zinc-200 first:mt-0">
      {children}
    </h4>
  ),
  p: ({ children }) => (
    <p className="my-1.5 leading-relaxed text-zinc-300 first:mt-0 last:mb-0">
      {children}
    </p>
  ),
  ul: ({ children }) => (
    <ul className="my-1.5 list-disc space-y-1 pl-5 text-zinc-300">
      {children}
    </ul>
  ),
  ol: ({ children }) => (
    <ol className="my-1.5 list-decimal space-y-1 pl-5 text-zinc-300">
      {children}
    </ol>
  ),
  li: ({ children }) => <li className="leading-relaxed">{children}</li>,
  blockquote: ({ children }) => (
    <blockquote className="my-2 border-l-2 border-zinc-600/80 pl-3 text-zinc-400 italic">
      {children}
    </blockquote>
  ),
  code: ({ className, children }) => {
    const isBlock = Boolean(className && className.includes("language-"));
    if (isBlock) {
      return (
        <code className="font-mono text-[11px] leading-relaxed text-zinc-200">
          {children}
        </code>
      );
    }
    return (
      <code className="rounded bg-white/10 px-1 py-0.5 font-mono text-[11px] text-zinc-100">
        {children}
      </code>
    );
  },
  pre: ({ children }) => (
    <pre className="my-2 overflow-x-auto rounded-lg border border-white/10 bg-black/50 p-2.5 font-mono text-[11px] leading-relaxed text-zinc-200">
      {children}
    </pre>
  ),
  hr: () => <hr className="my-3 border-white/10" />,
  table: ({ children }) => (
    <div className="my-2 overflow-x-auto rounded-lg border border-white/10">
      <table className="w-full border-collapse text-left text-xs">
        {children}
      </table>
    </div>
  ),
  thead: ({ children }) => (
    <thead className="bg-white/5 text-zinc-200">{children}</thead>
  ),
  th: ({ children }) => (
    <th className="border-b border-white/10 px-2.5 py-1.5 font-medium">
      {children}
    </th>
  ),
  td: ({ children }) => (
    <td className="border-b border-white/5 px-2.5 py-1.5 text-zinc-300">
      {children}
    </td>
  ),
  strong: ({ children }) => (
    <strong className="font-semibold text-zinc-100">{children}</strong>
  ),
};

interface SanitizedMarkdownProps {
  content: string;
  className?: string;
}

export function SanitizedMarkdown({
  content,
  className = "",
}: SanitizedMarkdownProps) {
  return (
    <div className={`text-xs break-words ${className}`}>
      <Markdown
        remarkPlugins={[remarkGfm]}
        rehypePlugins={[[rehypeSanitize, STAGE_MARKDOWN_SANITIZE_SCHEMA]]}
        components={markdownComponents}
      >
        {content}
      </Markdown>
    </div>
  );
}
