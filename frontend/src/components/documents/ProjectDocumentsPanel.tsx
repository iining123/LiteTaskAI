/* eslint-disable react-refresh/only-export-components -- formatDateTime is exported for unit tests */
import { useCallback, useEffect, useState } from "react";
import type { ComponentProps } from "react";
import { Button, Popconfirm, Table, Tag, Tooltip, Upload, message } from "antd";
import type { ColumnsType } from "antd/es/table";
import {
  DeleteOutlined,
  DownloadOutlined,
  EyeOutlined,
  FileTextOutlined,
  UploadOutlined,
} from "@ant-design/icons";
import {
  DOCUMENT_EXTENSIONS,
  canPreview,
  deleteProjectDocument,
  downloadFile,
  formatBytes,
  listProjectDocuments,
  uploadProjectDocument,
  validateDocumentFile,
} from "../../api/documentApi";
import type { ProjectDocument } from "../../api/documentApi";
import { parseUtcDate } from "../../utils/dateTime";
import DocumentPreviewModal from "./DocumentPreviewModal";
import styles from "./ProjectDocumentsPanel.module.css";

/**
 * Project documents tab: upload, list, view in the browser, download and delete.
 * Uploaded documents are also indexed for the AI Knowledge agent.
 */

const STATUS_TAGS: Record<string, { color: string; label: string; hint: string }> = {
  PENDING: { color: "gold", label: "Indexing", hint: "Being indexed for the AI assistant." },
  INDEXED: { color: "green", label: "Ready", hint: "Searchable by the AI assistant." },
  FAILED: { color: "red", label: "Index failed", hint: "Stored, but the AI assistant could not index it." },
};

// Preserve the table relationships when the mobile stylesheet stacks its rows.
const TABLE_COMPONENTS = {
  table: (props: ComponentProps<"table">) => <table {...props} role="table" />,
  header: {
    wrapper: (props: ComponentProps<"thead">) => <thead {...props} role="rowgroup" />,
    row: (props: ComponentProps<"tr">) => <tr {...props} role="row" />,
    cell: (props: ComponentProps<"th">) => <th {...props} role="columnheader" />,
  },
  body: {
    wrapper: (props: ComponentProps<"tbody">) => <tbody {...props} role="rowgroup" />,
    row: (props: ComponentProps<"tr">) => <tr {...props} role="row" />,
    cell: (props: ComponentProps<"td">) => <td {...props} role="cell" />,
  },
};

const errorMessage = (error: unknown, fallback: string) => {
  const response = (error as { response?: { status?: number; data?: { message?: string } } })?.response;
  if (response?.status === 413) return "The file is too large to upload.";
  return response?.data?.message || (error instanceof Error && error.message) || fallback;
};

/** The backend sends UTC timestamps without a zone; show them in the viewer's local time. */
export const formatDateTime = (value?: string) => {
  if (!value) return "";
  const date = parseUtcDate(value);
  return Number.isNaN(date.getTime())
    ? value
    : date.toLocaleString("en", { dateStyle: "medium", timeStyle: "short" });
};

function ProjectDocumentsPanel({ projectId, workspaceId }: { projectId: string; workspaceId: string }) {
  const [documents, setDocuments] = useState<ProjectDocument[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState("");
  const [uploading, setUploading] = useState(false);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [previewDoc, setPreviewDoc] = useState<ProjectDocument | null>(null);

  const refresh = useCallback(async () => {
    setLoading(true);
    setLoadError("");
    try {
      const page = await listProjectDocuments(projectId);
      setDocuments(page?.items ?? []);
    } catch (error) {
      setLoadError(errorMessage(error, "Could not load documents."));
    } finally {
      setLoading(false);
    }
  }, [projectId]);

  useEffect(() => {
    void refresh();
  }, [refresh]);

  const handleUpload = async (file: File) => {
    const problem = validateDocumentFile(file);
    if (problem) {
      message.error(problem);
      return;
    }
    setUploading(true);
    try {
      await uploadProjectDocument(projectId, workspaceId, file);
      message.success(`Uploaded ${file.name}.`);
      await refresh();
    } catch (error) {
      message.error(errorMessage(error, "Upload failed."));
    } finally {
      setUploading(false);
    }
  };

  const handleDownload = async (doc: ProjectDocument) => {
    setBusyId(doc.documentId);
    try {
      await downloadFile(doc.file);
    } catch (error) {
      message.error(errorMessage(error, "Download failed."));
    } finally {
      setBusyId(null);
    }
  };

  const handleDelete = async (doc: ProjectDocument) => {
    setBusyId(doc.documentId);
    try {
      await deleteProjectDocument(projectId, doc.documentId);
      message.success(`Moved ${doc.title} to the trash.`);
      setDocuments((current) => current.filter((item) => item.documentId !== doc.documentId));
    } catch (error) {
      message.error(errorMessage(error, "Could not delete the document."));
    } finally {
      setBusyId(null);
    }
  };

  const columns: ColumnsType<ProjectDocument> = [
    {
      title: "Document",
      key: "title",
      className: styles.documentCell,
      render: (_, doc) => (
        <div className={styles.nameCell}>
          <FileTextOutlined className={styles.fileIcon} />
          <div>
            <strong>{doc.title}</strong>
            <small>{doc.file?.filename}</small>
          </div>
        </div>
      ),
    },
    {
      title: "Size",
      key: "size",
      className: styles.sizeCell,
      width: 110,
      render: (_, doc) => formatBytes(doc.file?.size),
    },
    {
      title: "Uploaded",
      key: "uploadedAt",
      className: styles.uploadedCell,
      width: 190,
      render: (_, doc) => formatDateTime(doc.uploadedAt ?? doc.file?.uploadedAt),
    },
    {
      title: "AI index",
      key: "status",
      className: styles.statusCell,
      width: 130,
      render: (_, doc) => {
        const tag = STATUS_TAGS[doc.status] ?? { color: "default", label: doc.status, hint: "" };
        return (
          <Tooltip title={tag.hint}>
            <Tag color={tag.color}>{tag.label}</Tag>
          </Tooltip>
        );
      },
    },
    {
      title: <span className={styles.visuallyHidden}>Actions</span>,
      key: "actions",
      className: styles.actionsCell,
      width: 260,
      align: "right",
      render: (_, doc) => {
        const busy = busyId === doc.documentId;
        const viewable = canPreview(doc.file);
        return (
          <div className={styles.actions}>
            <Tooltip title={viewable ? "" : "This file type can only be downloaded."}>
              <Button
                size="small"
                icon={<EyeOutlined />}
                disabled={!viewable || busy}
                onClick={() => setPreviewDoc(doc)}
              >
                View
              </Button>
            </Tooltip>
            <Button
              size="small"
              icon={<DownloadOutlined />}
              disabled={busy}
              onClick={() => void handleDownload(doc)}
            >
              Download
            </Button>
            <Popconfirm
              title="Delete this document?"
              description="It moves to the project trash and can be restored for 30 days."
              okText="Delete"
              okButtonProps={{ danger: true }}
              onConfirm={() => handleDelete(doc)}
            >
              <Button size="small" danger icon={<DeleteOutlined />} disabled={busy} aria-label={`Delete ${doc.title}`} />
            </Popconfirm>
          </div>
        );
      },
    },
  ];

  return (
    <section className={styles.panel}>
      <div className={styles.header}>
        <div>
          <h2>Documents</h2>
          <p>PDF, Word, text and Markdown files up to 50 MB. The AI assistant can answer questions from them.</p>
        </div>
        <Upload
          accept={DOCUMENT_EXTENSIONS.map((extension) => `.${extension}`).join(",")}
          showUploadList={false}
          disabled={uploading}
          beforeUpload={(file) => {
            void handleUpload(file);
            return false;
          }}
        >
          <Button type="primary" icon={<UploadOutlined />} loading={uploading}>
            Upload document
          </Button>
        </Upload>
      </div>

      {loadError ? (
        <div className={styles.error} role="alert">
          {loadError} <Button size="small" onClick={() => void refresh()}>Retry</Button>
        </div>
      ) : (
        <Table
          className={styles.documentTable}
          components={TABLE_COMPONENTS}
          tableLayout="fixed"
          aria-label="Project documents"
          rowKey="documentId"
          columns={columns}
          dataSource={documents}
          loading={loading}
          pagination={false}
          locale={{ emptyText: "No documents yet. Upload one to share it with the team." }}
        />
      )}

      <DocumentPreviewModal
        open={Boolean(previewDoc)}
        title={previewDoc?.title ?? ""}
        file={previewDoc?.file ?? null}
        onClose={() => setPreviewDoc(null)}
      />
    </section>
  );
}

export default ProjectDocumentsPanel;
