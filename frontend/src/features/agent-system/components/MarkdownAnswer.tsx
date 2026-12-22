import Markdown, { type Components } from "react-markdown";
import remarkGfm from "remark-gfm";
import styles from "../AgentSystem.module.css";

// Keep the parser's safe URL defaults and avoid automatic image requests from AI output.
const MARKDOWN_COMPONENTS: Components = {
  a: ({ href, children }) => href ? <a href={href}>{children}</a> : <span>{children}</span>,
  img: ({ alt }) => <span>{alt}</span>,
  table: ({ children }) => <div className={styles.markdownTable} role="region" aria-label="Answer table" tabIndex={0}>
    <table>{children}</table>
  </div>,
};

/** Share safe Markdown rendering between streamed answers and cached task summaries. */
export default function MarkdownAnswer({ children }: { children: string }) {
  return <div className={styles.answerText}>
    <Markdown remarkPlugins={[remarkGfm]} components={MARKDOWN_COMPONENTS} skipHtml>{children}</Markdown>
  </div>;
}
