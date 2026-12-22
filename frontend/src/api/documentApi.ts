import request from "../utils/request";
import { API_BASE_URL } from "../config/api";
import type { PageResult } from "./workspaceApi";

/** Project documents API client: upload, list, delete, and fetching file content. */

export type StoredFile = {
  fileId: string;
  filename: string;
  contentType: string;
  size: number;
  uploadedAt?: string;
};

export type ProjectDocument = {
  documentId: string;
  projectId: string;
  title: string;
  /** RAG indexing state reported by infra-service, e.g. PENDING, INDEXED, FAILED. */
  status: string;
  file: StoredFile;
  uploadedBy?: string;
  uploadedAt?: string;
};

/** Mirrors FileValidationService: project documents accept these types up to 50 MB. */
export const DOCUMENT_EXTENSIONS = ["pdf", "docx", "txt", "md", "markdown"] as const;
export const DOCUMENT_MAX_BYTES = 50 * 1024 * 1024;

/** Content types the backend serves with `disposition=inline` for in-browser viewing. */
const VIEWABLE_TYPES = new Set([
  "application/pdf",
  "image/png",
  "image/jpeg",
  "image/webp",
  "image/gif",
  "text/plain",
  "text/markdown",
]);

export const isViewable = (contentType?: string) =>
  Boolean(contentType) && VIEWABLE_TYPES.has(contentType!.split(";")[0].trim().toLowerCase());

const DOCX_TYPE = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

/** Word (.docx) files, which the page renders itself because browsers cannot display them. */
export const isWordDocument = (file?: Pick<StoredFile, "contentType" | "filename">) =>
  Boolean(file) &&
  ((file!.contentType ?? "").split(";")[0].trim().toLowerCase() === DOCX_TYPE ||
    /\.docx$/i.test(file!.filename ?? ""));

/** Whether the Documents tab can show a preview: browser-viewable types plus Word. */
export const canPreview = (file?: Pick<StoredFile, "contentType" | "filename">) =>
  isViewable(file?.contentType) || isWordDocument(file);

/** Returns the extension-based rejection reason for a file, or null when it can be uploaded. */
export const validateDocumentFile = (file: File): string | null => {
  const extension = file.name.includes(".") ? file.name.split(".").pop()!.toLowerCase() : "";
  if (!(DOCUMENT_EXTENSIONS as readonly string[]).includes(extension)) {
    return "Only PDF, Word (.docx), text and Markdown files can be uploaded.";
  }
  if (file.size > DOCUMENT_MAX_BYTES) {
    return "Documents can be at most 50 MB.";
  }
  if (file.size === 0) {
    return "This file is empty.";
  }
  return null;
};

/** Lists a project's documents (newest first, as returned by the backend). */
export const listProjectDocuments = (projectId: string, pageNum = 1, pageSize = 50) =>
  request.get(`/projects/${projectId}/documents`, {
    params: { pageNum, pageSize },
  }) as Promise<PageResult<ProjectDocument>>;

/**
 * Finds one document of a project by id, paging through the list. Returns null when it no longer
 * exists (for example, an AI answer cites a document that was since deleted).
 */
export const findProjectDocument = async (projectId: string, documentId: string) => {
  const pageSize = 100;
  for (let pageNum = 1; pageNum <= 20; pageNum++) {
    const page = await listProjectDocuments(projectId, pageNum, pageSize);
    const match = page?.items?.find((item) => item.documentId === documentId);
    if (match) return match;
    if (!page?.items || page.items.length < pageSize) break;
  }
  return null;
};

/** Uploads a document to a project. The title defaults to the file name without its extension. */
export const uploadProjectDocument = (
  projectId: string,
  workspaceId: string,
  file: File,
  title?: string
) => {
  const form = new FormData();
  form.append("file", file);
  form.append("workspaceId", workspaceId);
  form.append("title", (title ?? file.name.replace(/\.[^.]+$/, "")).trim() || file.name);
  // Uploads of up to 50 MB need far longer than the shared 10 s timeout.
  return request.post(`/projects/${projectId}/documents`, form, {
    timeout: 5 * 60 * 1000,
  }) as Promise<ProjectDocument>;
};

/** Moves a document to the project's trash (restorable for 30 days). */
export const deleteProjectDocument = (projectId: string, documentId: string) =>
  request.delete(`/projects/${projectId}/documents/${documentId}`);

/**
 * Fetches a stored file as a Blob. The download endpoint needs the bearer token, which plain
 * `<a href>` / `<iframe src>` cannot send, so the page fetches it and uses an object URL.
 */
export const fetchFileBlob = async (fileId: string, inline: boolean): Promise<Blob> => {
  const token = localStorage.getItem("accessToken");
  const query = inline ? "?disposition=inline" : "";
  const response = await fetch(
    `${API_BASE_URL}/files/${encodeURIComponent(fileId)}/download${query}`,
    { headers: token ? { Authorization: `Bearer ${token}` } : {} }
  );
  if (!response.ok) {
    let message = `Could not load the file (HTTP ${response.status}).`;
    try {
      const body = await response.json();
      if (body?.message) message = body.message;
    } catch {
      // Non-JSON error body: keep the status message.
    }
    throw new Error(message);
  }
  return response.blob();
};

/** Saves a stored file to the user's computer under its original name. */
export const downloadFile = async (file: StoredFile) => {
  const blob = await fetchFileBlob(file.fileId, false);
  const url = URL.createObjectURL(blob);
  const link = document.createElement("a");
  link.href = url;
  link.download = file.filename;
  document.body.appendChild(link);
  link.click();
  link.remove();
  window.setTimeout(() => URL.revokeObjectURL(url), 60_000);
};

/** Human-readable size, e.g. "1.4 MB". */
export const formatBytes = (bytes: number) => {
  if (!Number.isFinite(bytes) || bytes < 0) return "";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
};
