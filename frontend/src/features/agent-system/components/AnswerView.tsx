/** Streamed answer with clickable citations and notices. */

import type { RequestView } from "../state";
import type { Citation } from "../types";
import CitationLink from "./CitationLink";
import MarkdownAnswer from "./MarkdownAnswer";
import styles from "../AgentSystem.module.css";

interface Props {
  view: RequestView;
  hideSourceSnippets?: boolean;
}

const SOURCE_KIND_LABELS: Record<Citation["kind"], string> = {
  TASK: "Task", COMMENT: "Comment", DOCUMENT: "Document",
};

export default function AnswerView({ view, hideSourceSnippets = false }: Props) {
  if (!view.answer && !view.notices.length && !view.citations.length) return null;
  // Label standalone Planning summaries without mislabeling a combined Agent answer.
  const runs = Object.values(view.agents);
  const answerHeading = runs.length > 0 && runs.every((run) => run.agentId === "planning") ? "Summary" : "Answer";
  return (
    <section className={styles.answer} aria-label="AI answer">
      {view.answer && <div>
        <h3 className={styles.answerHeading}>{answerHeading}</h3>
        <MarkdownAnswer>{view.answer}</MarkdownAnswer>
      </div>}
      {view.notices.map((n, i) => (
        <div key={i} role="note" className={styles.notice}>
          {n.message}
        </div>
      ))}
      {view.citations.length > 0 && <div className={styles.sources}>
        <h3 className={styles.answerHeading}>Sources</h3>
        <ol className={styles.citations}>
          {view.citations.map((c, index) => (
            <li key={c.id}>
              <span className={styles.citationNumber}>[{index + 1}]</span>
              <div className={styles.citationContent}>
                <div className={styles.citationHeader}>
                  <CitationLink citation={c}>{c.title}</CitationLink>
                  <span className={styles.citationKind}>{"\u00b7 "}{SOURCE_KIND_LABELS[c.kind] ?? c.kind}</span>
                </div>
                {/* Saved conversations keep the source type while omitting the excerpt. */}
                {!hideSourceSnippets && c.snippet && <small>{c.snippet}</small>}
              </div>
            </li>
          ))}
        </ol>
      </div>}
    </section>
  );
}
