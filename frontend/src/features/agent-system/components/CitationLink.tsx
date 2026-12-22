/** Shared source navigation; missing or unsafe links never become clickable. */
import { useState, type ReactNode } from "react";
import { Link, useInRouterContext } from "react-router-dom";
import { findProjectDocument } from "../../../api/documentApi";
import type { StoredFile } from "../../../api/documentApi";
import DocumentPreviewModal from "../../../components/documents/DocumentPreviewModal";
import type { Citation } from "../types";

export default function CitationLink({ citation, children }: {
  citation?: Citation;
  children: ReactNode;
}) {
  const inRouter = useInRouterContext();
  const [open, setOpen] = useState(false);
  const [file, setFile] = useState<StoredFile | null>(null);
  const [error, setError] = useState("");
  const link = citation?.link;
  // Preserve the ASCII control/space and backslash guard without a control-character regex.
  const clean = typeof link === "string" && link === link.trim() && !link.includes("\\")
    && !Array.from(link).some((character) => {
      const code = character.charCodeAt(0);
      return code <= 0x20 || code === 0x7f;
    });
  const internal = clean && /^\/(?!\/)/.test(link);
  let external = false;
  if (clean && !internal) {
    try {
      const url = new URL(link);
      external = (url.protocol === "http:" || url.protocol === "https:") && !url.username && !url.password;
    } catch {
      // Invalid source URLs remain visible without a navigation action.
    }
  }
  if (!internal && !external) {
    return <span aria-disabled="true" title="Source unavailable">{children}</span>;
  }
  const title = citation?.title || "View supporting evidence";
  const documentPath = internal && citation?.kind === "DOCUMENT"
    ? link!.match(/^\/projects\/([^/]+)\/documents\/([^/]+)$/) : null;
  if (documentPath) {
    // Open the document itself in a preview, with the cited passage on top; Download stays in the footer.
    async function openPreview() {
      setOpen(true); setFile(null); setError("");
      try {
        const doc = await findProjectDocument(documentPath![1], documentPath![2]);
        if (doc) setFile(doc.file);
        else setError("This document is no longer available in the project.");
      } catch (failure) {
        setError(failure instanceof Error ? failure.message : "Could not open the source document.");
      }
    }
    const excerpt = citation?.snippet ? (
      <div style={{ marginBottom: 12, padding: "10px 12px", borderLeft: "3px solid #635bff", background: "#f5f5ff", borderRadius: 4 }}>
        <div style={{ fontSize: 12, fontWeight: 700, color: "#5b54f3", marginBottom: 4 }}>Cited passage</div>
        <div style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere" }}>{citation.snippet}</div>
      </div>
    ) : null;
    return <>
      <a href={link} title={title} onClick={event => { event.preventDefault(); void openPreview(); }}>{children}</a>
      <DocumentPreviewModal open={open} title={title} file={file} lookupError={error || undefined}
        header={excerpt} onClose={() => setOpen(false)} />
    </>;
  }
  // Router links also preserve the isolated preview's MemoryRouter entry.
  return internal && inRouter
    ? <Link to={link!} title={title}>{children}</Link>
    : <a href={link} title={title}>{children}</a>;
}
