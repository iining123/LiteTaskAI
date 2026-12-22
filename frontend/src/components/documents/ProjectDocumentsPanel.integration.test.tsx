import { render, screen, waitFor, within } from "@testing-library/react";
import { ConfigProvider } from "antd";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import {
  deleteProjectDocument,
  downloadFile,
  fetchFileBlob,
  listProjectDocuments,
  uploadProjectDocument,
} from "../../api/documentApi";
import type { ProjectDocument } from "../../api/documentApi";
import { renderAsync } from "docx-preview";
import ProjectDocumentsPanel, { formatDateTime } from "./ProjectDocumentsPanel";
import { sanitizeLinks } from "./DocumentPreviewModal";

vi.mock("docx-preview", () => ({
  renderAsync: vi.fn(async (_blob: Blob, container: HTMLElement) => {
    container.innerHTML = '<section class="docx"><p>Rendered Word content</p><a href="javascript:alert(1)">bad link</a></section>';
  }),
}));

vi.mock("../../api/documentApi", async (original) => ({
  ...await original<typeof import("../../api/documentApi")>(),
  listProjectDocuments: vi.fn(),
  uploadProjectDocument: vi.fn(),
  deleteProjectDocument: vi.fn(),
  fetchFileBlob: vi.fn(),
  downloadFile: vi.fn(),
}));

const doc = (overrides: Partial<ProjectDocument> & { contentType?: string; filename?: string }): ProjectDocument => ({
  documentId: overrides.documentId ?? "d-1",
  projectId: "p-1",
  title: overrides.title ?? "Spec",
  status: overrides.status ?? "INDEXED",
  uploadedAt: "2026-11-18T10:00:00",
  file: {
    fileId: `f-${overrides.documentId ?? "d-1"}`,
    filename: overrides.filename ?? "spec.pdf",
    contentType: overrides.contentType ?? "application/pdf",
    size: 2048,
  },
});

const page = (items: ProjectDocument[]) => ({ items, page: 1, size: 50, total: items.length, totalPages: 1, hasNext: false });

function mount() {
  return render(<ProjectDocumentsPanel projectId="p-1" workspaceId="w-1" />, {
    wrapper: ({ children }) => <ConfigProvider theme={{ token: { motion: false } }}>{children}</ConfigProvider>,
  });
}

const rowOf = async (title: string) => (await screen.findByText(title)).closest("tr") as HTMLElement;

describe("ProjectDocumentsPanel", () => {
  beforeEach(() => {
    vi.mocked(listProjectDocuments).mockReset();
    vi.mocked(uploadProjectDocument).mockReset();
    vi.mocked(deleteProjectDocument).mockReset();
    vi.mocked(fetchFileBlob).mockReset();
    vi.mocked(downloadFile).mockReset();
    URL.createObjectURL = vi.fn(() => "blob:preview");
    URL.revokeObjectURL = vi.fn();
    // antd's Table watches responsive breakpoints; jsdom has no matchMedia.
    window.matchMedia ??= ((query: string) => ({
      matches: false, media: query, onchange: null,
      addListener: vi.fn(), removeListener: vi.fn(),
      addEventListener: vi.fn(), removeEventListener: vi.fn(), dispatchEvent: vi.fn(),
    })) as unknown as typeof window.matchMedia;
  });

  it("lists documents with size and index status", async () => {
    vi.mocked(listProjectDocuments).mockResolvedValue(page([doc({}), doc({ documentId: "d-2", title: "Notes", status: "PENDING", filename: "notes.md", contentType: "text/markdown" })]));
    mount();

    const row = await rowOf("Spec");
    expect(within(row).getByText("spec.pdf")).toBeInTheDocument();
    expect(within(row).getByText("2.0 KB")).toBeInTheDocument();
    expect(within(row).getByText("Ready")).toBeInTheDocument();
    expect(within(await rowOf("Notes")).getByText("Indexing")).toBeInTheDocument();
  });

  it("formats zone-less backend timestamps the same as explicit UTC ones", () => {
    expect(formatDateTime("2026-11-18T10:20:00")).toBe(formatDateTime("2026-11-18T10:20:00Z"));
    expect(formatDateTime(undefined)).toBe("");
  });

  it("shows an empty state", async () => {
    vi.mocked(listProjectDocuments).mockResolvedValue(page([]));
    mount();

    expect(await screen.findByText(/No documents yet/)).toBeInTheDocument();
  });

  it("uploads a document and refreshes the list", async () => {
    const user = userEvent.setup();
    vi.mocked(listProjectDocuments).mockResolvedValueOnce(page([])).mockResolvedValueOnce(page([doc({ title: "Plan" })]));
    vi.mocked(uploadProjectDocument).mockResolvedValue(doc({ title: "Plan" }));
    const { container } = mount();
    await screen.findByText(/No documents yet/);

    const input = container.querySelector('input[type="file"]') as HTMLInputElement;
    await user.upload(input, new File(["%PDF"], "Plan.pdf", { type: "application/pdf" }));

    await waitFor(() => expect(uploadProjectDocument).toHaveBeenCalledWith("p-1", "w-1", expect.any(File)));
    expect(await screen.findByText("Plan")).toBeInTheDocument();
  });

  it("does not upload unsupported file types", async () => {
    const user = userEvent.setup({ applyAccept: false });
    vi.mocked(listProjectDocuments).mockResolvedValue(page([]));
    const { container } = mount();
    await screen.findByText(/No documents yet/);

    const input = container.querySelector('input[type="file"]') as HTMLInputElement;
    await user.upload(input, new File(["x"], "virus.exe"));

    expect(await screen.findByText(/Only PDF/)).toBeInTheDocument();
    expect(uploadProjectDocument).not.toHaveBeenCalled();
  });

  it("views a PDF inline in a frame", async () => {
    const user = userEvent.setup();
    vi.mocked(listProjectDocuments).mockResolvedValue(page([doc({})]));
    vi.mocked(fetchFileBlob).mockResolvedValue(new Blob(["%PDF"], { type: "application/pdf" }));
    mount();

    await user.click(within(await rowOf("Spec")).getByRole("button", { name: /View/ }));

    expect(fetchFileBlob).toHaveBeenCalledWith("f-d-1", true);
    const frame = await screen.findByTitle("Spec");
    expect(frame.tagName).toBe("IFRAME");
    expect(frame).toHaveAttribute("src", "blob:preview");
  });

  it("views Markdown as text", async () => {
    const user = userEvent.setup();
    vi.mocked(listProjectDocuments).mockResolvedValue(page([doc({ title: "Notes", filename: "notes.md", contentType: "text/markdown" })]));
    vi.mocked(fetchFileBlob).mockResolvedValue(new Blob(["# Heading\nBody"], { type: "text/plain" }));
    mount();

    await user.click(within(await rowOf("Notes")).getByRole("button", { name: /View/ }));

    expect(await screen.findByText(/# Heading/)).toBeInTheDocument();
  });

  it("previews Word files with docx-preview", async () => {
    const user = userEvent.setup();
    vi.mocked(listProjectDocuments).mockResolvedValue(page([doc({
      title: "Brief", filename: "brief.docx",
      contentType: "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    })]));
    const blob = new Blob(["PK"], { type: "application/vnd.openxmlformats-officedocument.wordprocessingml.document" });
    vi.mocked(fetchFileBlob).mockResolvedValue(blob);
    mount();

    await user.click(within(await rowOf("Brief")).getByRole("button", { name: /View/ }));

    // Word is fetched as a normal download, then rendered in the page.
    expect(fetchFileBlob).toHaveBeenCalledWith("f-d-1", false);
    await waitFor(() => expect(renderAsync).toHaveBeenCalledWith(blob, expect.any(HTMLElement), undefined, expect.any(Object)));
    expect(await screen.findByText("Rendered Word content")).toBeInTheDocument();
    // An unsafe link inside the document is neutralised.
    expect(screen.getByText("bad link")).not.toHaveAttribute("href");
  });

  it("shows a message when a Word file cannot be rendered", async () => {
    const user = userEvent.setup();
    vi.mocked(listProjectDocuments).mockResolvedValue(page([doc({ title: "Broken", filename: "broken.docx", contentType: "application/octet-stream" })]));
    vi.mocked(fetchFileBlob).mockResolvedValue(new Blob(["not a docx"]));
    vi.mocked(renderAsync).mockRejectedValueOnce(new Error("bad zip"));
    mount();

    await user.click(within(await rowOf("Broken")).getByRole("button", { name: /View/ }));

    expect(await screen.findByText(/could not be previewed/)).toBeInTheDocument();
  });

  it("only offers download for types it cannot preview", async () => {
    const user = userEvent.setup();
    vi.mocked(listProjectDocuments).mockResolvedValue(page([doc({ title: "Archive", filename: "archive.zip", contentType: "application/zip" })]));
    vi.mocked(downloadFile).mockResolvedValue();
    mount();

    const row = await rowOf("Archive");
    expect(within(row).getByRole("button", { name: /View/ })).toBeDisabled();
    await user.click(within(row).getByRole("button", { name: /Download/ }));

    expect(downloadFile).toHaveBeenCalledWith(expect.objectContaining({ fileId: "f-d-1", filename: "archive.zip" }));
  });

  it("keeps only safe links in rendered Word content", () => {
    const root = document.createElement("div");
    root.innerHTML = '<a href="https://example.com">web</a><a href="javascript:alert(1)">js</a><a href="#_Toc1">toc</a><a href="mailto:a@b.co">mail</a>';
    sanitizeLinks(root);
    const [web, js, toc, mail] = Array.from(root.querySelectorAll("a"));
    expect(web).toHaveAttribute("target", "_blank");
    expect(web).toHaveAttribute("rel", "noopener noreferrer");
    expect(js).not.toHaveAttribute("href");
    expect(toc).toHaveAttribute("href", "#_Toc1");
    expect(mail).toHaveAttribute("href", "mailto:a@b.co");
  });

  it("deletes a document after confirmation", async () => {
    const user = userEvent.setup();
    vi.mocked(listProjectDocuments).mockResolvedValue(page([doc({})]));
    vi.mocked(deleteProjectDocument).mockResolvedValue(undefined as never);
    mount();

    await user.click(within(await rowOf("Spec")).getByRole("button", { name: "Delete Spec" }));
    await user.click(await screen.findByRole("button", { name: "Delete" }));

    await waitFor(() => expect(deleteProjectDocument).toHaveBeenCalledWith("p-1", "d-1"));
    await waitFor(() => expect(screen.queryByText("spec.pdf")).not.toBeInTheDocument());
  });
});
