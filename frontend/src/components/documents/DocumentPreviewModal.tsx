/* eslint-disable react-refresh/only-export-components -- sanitizeLinks is exported for unit tests */
import { useEffect, useRef, useState } from "react";
import type { ReactNode } from "react";
import { Button, Modal, message } from "antd";
import { DownloadOutlined } from "@ant-design/icons";
import { canPreview, downloadFile, fetchFileBlob, isWordDocument } from "../../api/documentApi";
import type { StoredFile } from "../../api/documentApi";
import styles from "./DocumentPreviewModal.module.css";

/**
 * Shared document preview: PDF in the browser's viewer, images, plain text and Markdown, and Word
 * (.docx) rendered in the page. Used by the Documents tab and by AI answer source links.
 */

type Content =
  | { kind: "frame"; url: string }
  | { kind: "image"; url: string }
  | { kind: "text"; text: string }
  | { kind: "word"; blob: Blob };

/** Keeps only http(s) and mailto links from a rendered Word file, and opens them in a new tab. */
export const sanitizeLinks = (root: HTMLElement) => {
  root.querySelectorAll("a[href]").forEach((link) => {
    const href = link.getAttribute("href") ?? "";
    if (href.startsWith("#")) return; // internal bookmarks within the document
    if (!/^(https?:|mailto:)/i.test(href.trim())) {
      link.removeAttribute("href");
      return;
    }
    link.setAttribute("target", "_blank");
    link.setAttribute("rel", "noopener noreferrer");
  });
};

/** Renders a .docx with docx-preview, which is loaded on first use only. */
function WordPreview({ blob }: { blob: Blob }) {
  const containerRef = useRef<HTMLDivElement>(null);
  const [state, setState] = useState<"loading" | "ready" | "error">("loading");

  useEffect(() => {
    let cancelled = false;
    const container = containerRef.current;
    if (!container) return;
    setState("loading");
    import("docx-preview")
      .then(({ renderAsync }) =>
        renderAsync(blob, container, undefined, {
          className: "docx",
          inWrapper: true,
          ignoreLastRenderedPageBreak: true,
          experimental: false,
        })
      )
      .then(() => {
        if (cancelled) return;
        sanitizeLinks(container);
        setState("ready");
      })
      .catch(() => {
        if (!cancelled) setState("error");
      });
    return () => {
      cancelled = true;
      container.replaceChildren();
    };
  }, [blob]);

  return (
    <div className={styles.word}>
      {state === "loading" && <p className={styles.status}>Rendering document...</p>}
      {state === "error" && (
        <p className={styles.status} role="alert">
          This Word document could not be previewed. Download it to open it in Word.
        </p>
      )}
      <div ref={containerRef} data-testid="word-preview" />
    </div>
  );
}

const errorText = (error: unknown) => (error instanceof Error && error.message) || "Could not open the document.";

type Props = {
  open: boolean;
  title: string;
  /** The stored file to show; null while the caller is still looking it up. */
  file: StoredFile | null;
  /** Set when the caller could not find the file, e.g. the document was deleted. */
  lookupError?: string;
  /** Optional content above the preview, such as the passage an AI answer cited. */
  header?: ReactNode;
  onClose: () => void;
};

function DocumentPreviewModal({ open, title, file, lookupError, header, onClose }: Props) {
  const [content, setContent] = useState<Content | null>(null);
  const [loadError, setLoadError] = useState("");
  const [downloading, setDownloading] = useState(false);
  const previewable = Boolean(file) && canPreview(file!);

  useEffect(() => {
    if (!open || !file || !previewable) return;
    let cancelled = false;
    let objectUrl: string | null = null;
    setContent(null);
    setLoadError("");
    (async () => {
      try {
        if (isWordDocument(file)) {
          // The backend never serves Word inline, so fetch it as a download and render it here.
          const blob = await fetchFileBlob(file.fileId, false);
          if (!cancelled) setContent({ kind: "word", blob });
          return;
        }
        const blob = await fetchFileBlob(file.fileId, true);
        if (cancelled) return;
        const type = (blob.type || file.contentType || "").toLowerCase();
        if (type.startsWith("text/")) {
          setContent({ kind: "text", text: await blob.text() });
        } else {
          objectUrl = URL.createObjectURL(blob);
          setContent(type.startsWith("image/") ? { kind: "image", url: objectUrl } : { kind: "frame", url: objectUrl });
        }
      } catch (error) {
        if (!cancelled) setLoadError(errorText(error));
      }
    })();
    return () => {
      cancelled = true;
      if (objectUrl) URL.revokeObjectURL(objectUrl);
    };
  }, [open, file, previewable]);

  const handleDownload = async () => {
    if (!file) return;
    setDownloading(true);
    try {
      await downloadFile(file);
    } catch (error) {
      message.error(errorText(error));
    } finally {
      setDownloading(false);
    }
  };

  let body: ReactNode;
  if (lookupError) {
    body = <p className={styles.status} role="alert">{lookupError}</p>;
  } else if (!file) {
    body = <p className={styles.status}>Loading document...</p>;
  } else if (!previewable) {
    body = <p className={styles.status}>This file type cannot be previewed. Download it to open it.</p>;
  } else if (loadError) {
    body = <p className={styles.status} role="alert">{loadError}</p>;
  } else if (!content) {
    body = <p className={styles.status}>Loading document...</p>;
  } else if (content.kind === "frame") {
    body = <iframe className={styles.frame} src={content.url} title={title} />;
  } else if (content.kind === "image") {
    body = <img className={styles.image} src={content.url} alt={title} />;
  } else if (content.kind === "text") {
    body = <pre className={styles.text}>{content.text}</pre>;
  } else {
    body = <WordPreview blob={content.blob} />;
  }

  return (
    <Modal
      open={open}
      title={title}
      onCancel={onClose}
      width="min(1000px, 92vw)"
      destroyOnHidden
      footer={
        <Button icon={<DownloadOutlined />} disabled={!file} loading={downloading} onClick={() => void handleDownload()}>
          Download original document
        </Button>
      }
    >
      {header}
      {body}
    </Modal>
  );
}

export default DocumentPreviewModal;
