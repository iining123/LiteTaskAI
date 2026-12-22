/** Fallback output renderer for Agents without a dedicated component. */

interface Props {
  output: Record<string, unknown>;
}
import styles from "../AgentSystem.module.css";

export default function GenericOutput({ output }: Props) {
  const summary = typeof output.summary === "string" ? output.summary : null;
  const fields = Object.fromEntries(Object.entries(output).filter(([key]) => key !== "summary"));
  return <>{summary && <p>{summary}</p>}{Object.keys(fields).length > 0 && <pre className={styles.json}>{JSON.stringify(fields, null, 2)}</pre>}</>;
}
