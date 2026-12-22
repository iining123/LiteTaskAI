import { afterEach, describe, expect, it, vi } from "vitest";
import request from "../utils/request";
import {
  canPreview,
  findProjectDocument,
  isWordDocument,
  fetchFileBlob,
  formatBytes,
  isViewable,
  uploadProjectDocument,
  validateDocumentFile,
} from "./documentApi";

vi.mock("../utils/request", () => ({ default: { get: vi.fn(), post: vi.fn(), delete: vi.fn() } }));

const fileOf = (name: string, size: number) => {
  const file = new File(["x"], name);
  Object.defineProperty(file, "size", { value: size });
  return file;
};

describe("validateDocumentFile", () => {
  it("accepts the document types infra-service allows", () => {
    for (const name of ["a.pdf", "b.DOCX", "c.txt", "d.md", "e.markdown"]) {
      expect(validateDocumentFile(fileOf(name, 10))).toBeNull();
    }
  });

  it("rejects other types, oversized and empty files", () => {
    expect(validateDocumentFile(fileOf("photo.png", 10))).toMatch(/Only PDF/);
    expect(validateDocumentFile(fileOf("noextension", 10))).toMatch(/Only PDF/);
    expect(validateDocumentFile(fileOf("big.pdf", 50 * 1024 * 1024 + 1))).toMatch(/50 MB/);
    expect(validateDocumentFile(fileOf("empty.pdf", 0))).toMatch(/empty/);
  });
});

describe("isViewable", () => {
  it("matches the types the backend serves inline", () => {
    expect(isViewable("application/pdf")).toBe(true);
    expect(isViewable("text/markdown; charset=UTF-8")).toBe(true);
    expect(isViewable("image/PNG")).toBe(true);
    expect(isViewable("application/vnd.openxmlformats-officedocument.wordprocessingml.document")).toBe(false);
    expect(isViewable("text/html")).toBe(false);
    expect(isViewable(undefined)).toBe(false);
  });
});

describe("Word detection and preview support", () => {
  const DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

  it("recognises Word by content type or by .docx name", () => {
    expect(isWordDocument({ contentType: DOCX, filename: "plan" })).toBe(true);
    expect(isWordDocument({ contentType: "application/octet-stream", filename: "Plan.DOCX" })).toBe(true);
    expect(isWordDocument({ contentType: "application/pdf", filename: "plan.pdf" })).toBe(false);
    expect(isWordDocument(undefined)).toBe(false);
  });

  it("previews browser types and Word, nothing else", () => {
    expect(canPreview({ contentType: DOCX, filename: "a.docx" })).toBe(true);
    expect(canPreview({ contentType: "application/pdf", filename: "a.pdf" })).toBe(true);
    expect(canPreview({ contentType: "application/zip", filename: "a.zip" })).toBe(false);
  });
});

describe("formatBytes", () => {
  it("formats sizes", () => {
    expect(formatBytes(512)).toBe("512 B");
    expect(formatBytes(1536)).toBe("1.5 KB");
    expect(formatBytes(6 * 1024 * 1024)).toBe("6.0 MB");
  });
});

describe("findProjectDocument", () => {
  const docOf = (id: string) => ({ documentId: id, projectId: "p", title: id, status: "INDEXED",
    file: { fileId: `f-${id}`, filename: `${id}.pdf`, contentType: "application/pdf", size: 1 } });

  it("pages through the list until it finds the document", async () => {
    const full = Array.from({ length: 100 }, (_, i) => docOf(`a${i}`));
    vi.mocked(request.get).mockReset()
      .mockResolvedValueOnce({ items: full })
      .mockResolvedValueOnce({ items: [docOf("target")] });

    const found = await findProjectDocument("p", "target");

    expect(found?.file.fileId).toBe("f-target");
    expect(request.get).toHaveBeenCalledTimes(2);
  });

  it("returns null when the document is gone", async () => {
    vi.mocked(request.get).mockReset().mockResolvedValueOnce({ items: [docOf("other")] });

    expect(await findProjectDocument("p", "missing")).toBeNull();
  });
});

describe("uploadProjectDocument", () => {
  it("posts multipart form data with a title from the file name and a long timeout", async () => {
    vi.mocked(request.post).mockResolvedValue({ documentId: "d-1" });

    await uploadProjectDocument("p-1", "w-1", fileOf("Requirements v2.pdf", 10));

    const [url, form, config] = vi.mocked(request.post).mock.calls[0] as [string, FormData, { timeout: number }];
    expect(url).toBe("/projects/p-1/documents");
    expect(form.get("workspaceId")).toBe("w-1");
    expect(form.get("title")).toBe("Requirements v2");
    expect((form.get("file") as File).name).toBe("Requirements v2.pdf");
    expect(config.timeout).toBeGreaterThan(60_000);
  });
});

describe("fetchFileBlob", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  it("sends the bearer token and asks for inline display when viewing", async () => {
    localStorage.setItem("accessToken", "token-1");
    const fetchMock = vi.fn().mockResolvedValue(new Response("hello", { status: 200 }));
    vi.stubGlobal("fetch", fetchMock);

    const blob = await fetchFileBlob("f-1", true);

    expect(await blob.text()).toBe("hello");
    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toMatch(/\/files\/f-1\/download\?disposition=inline$/);
    expect(init.headers).toEqual({ Authorization: "Bearer token-1" });
  });

  it("surfaces the backend error message", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ code: 403, message: "No access to this file" }), { status: 403 })
    ));

    await expect(fetchFileBlob("f-1", false)).rejects.toThrow("No access to this file");
  });
});
