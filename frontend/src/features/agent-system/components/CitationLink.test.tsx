import { render, screen, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { expect, it, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fetchFileBlob, findProjectDocument } from "../../../api/documentApi";
import CitationLink from "./CitationLink";
import type { Citation } from "../types";

vi.mock("../../../api/documentApi", async (original) => ({
  ...await original<typeof import("../../../api/documentApi")>(),
  findProjectDocument: vi.fn(),
  fetchFileBlob: vi.fn(),
  downloadFile: vi.fn(),
}));

function renderLink(link?: string) {
  const citation: Citation | undefined = link === undefined ? undefined
    : { id: "source", kind: "TASK", refId: "task", title: "Evidence", link };
  return render(<MemoryRouter><CitationLink citation={citation}>Citation 1</CitationLink></MemoryRouter>);
}

it.each(["/projects/project-a/board?issue=task-a", "https://example.invalid/evidence", "http://example.invalid/evidence"])(
  "keeps a safe source clickable: %s", (link) => {
    renderLink(link);
    expect(screen.getByRole("link", { name: "Citation 1" })).toHaveAttribute("href", link);
  },
);

it.each([undefined, "", "//example.invalid/evidence", "javascript:alert(1)", "https://user:password@example.invalid/evidence", "/projects\\project-a"])(
  "keeps a missing or unsafe source disabled: %s", (link) => {
    renderLink(link);
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(screen.getByText("Citation 1")).toHaveAttribute("aria-disabled", "true");
  },
);

it("rejects every ASCII control, space and DEL inside a source URL", () => {
  // Preserve the full range previously rejected by the control-character regex.
  for (const code of [...Array.from({ length: 33 }, (_, index) => index), 0x7f]) {
    const view = renderLink(`https://example.invalid/a${String.fromCharCode(code)}b`);
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    view.unmount();
  }
});

const documentCitation: Citation = { id: "doc", kind: "DOCUMENT", refId: "doc-1",
  title: "Release Guide", snippet: "Approver: Hu", link: "/projects/p/documents/doc-1" };

it("opens a document source as a preview, with its excerpt and original download action", async () => {
  const user = userEvent.setup();
  URL.createObjectURL = vi.fn(() => "blob:source");
  URL.revokeObjectURL = vi.fn();
  vi.mocked(findProjectDocument).mockResolvedValue({ documentId: "doc-1", projectId: "p", title: "Release Guide",
    status: "INDEXED", file: { fileId: "file-1", filename: "guide.pdf", contentType: "application/pdf", size: 10 } });
  vi.mocked(fetchFileBlob).mockResolvedValue(new Blob(["%PDF"], { type: "application/pdf" }));
  render(<MemoryRouter><CitationLink citation={documentCitation}>Source document</CitationLink></MemoryRouter>);

  await user.click(screen.getByRole("link", { name: "Source document" }));

  const dialog = await screen.findByRole("dialog", { name: "Release Guide" });
  expect(findProjectDocument).toHaveBeenCalledWith("p", "doc-1");
  expect(within(dialog).getByText("Cited passage")).toBeInTheDocument();
  expect(within(dialog).getByText("Approver: Hu")).toBeInTheDocument();
  // The document itself is shown, not downloaded.
  expect(await within(dialog).findByTitle("Release Guide")).toHaveAttribute("src", "blob:source");
  expect(fetchFileBlob).toHaveBeenCalledWith("file-1", true);
  expect(screen.getByRole("button", { name: /Download original document/ })).toBeEnabled();
});

it("explains when the cited document no longer exists", async () => {
  const user = userEvent.setup();
  vi.mocked(findProjectDocument).mockResolvedValue(null);
  render(<MemoryRouter><CitationLink citation={documentCitation}>Source document</CitationLink></MemoryRouter>);

  await user.click(screen.getByRole("link", { name: "Source document" }));

  expect(await screen.findByText("This document is no longer available in the project.")).toBeInTheDocument();
  expect(screen.getByText("Approver: Hu")).toBeInTheDocument();
  expect(screen.getByRole("button", { name: /Download original document/ })).toBeDisabled();
});
