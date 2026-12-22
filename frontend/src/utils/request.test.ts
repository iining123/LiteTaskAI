import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type {
  AxiosResponse,
  InternalAxiosRequestConfig,
} from "axios";

import request from "./request";

function envelopeResponse(
  data: unknown,
  status = 200,
  code = 0
): AxiosResponse {
  return {
    data: { code, data, message: undefined },
    status,
    statusText: "OK",
    headers: {},
    config: { headers: {} },
  } as unknown as AxiosResponse;
}

const originalAdapter = request.defaults.adapter;
const capturedConfigs: InternalAxiosRequestConfig[] = [];

beforeEach(() => {
  localStorage.clear();
  capturedConfigs.length = 0;
});

afterEach(() => {
  request.defaults.adapter = originalAdapter;
  vi.restoreAllMocks();
});

function installMockAdapter(
  responder: (config: InternalAxiosRequestConfig) => Promise<AxiosResponse>
) {
  request.defaults.adapter = async (config: InternalAxiosRequestConfig) => {
    capturedConfigs.push(config);
    return responder(config);
  };
}

describe("request instance", () => {
  it("unwraps the { code, data } envelope so callers receive data directly", async () => {
    installMockAdapter(() => Promise.resolve(envelopeResponse({ value: 42 })));

    const result = await request.get("/anything");
    expect(result).toEqual({ value: 42 });
  });

  it("attaches the access token and a request id to every request", async () => {
    localStorage.setItem("accessToken", "tok-123");
    installMockAdapter(() => Promise.resolve(envelopeResponse({ ok: true })));

    await request.get("/authed");

    const headers = capturedConfigs[0].headers;
    expect(headers.Authorization).toBe("Bearer tok-123");
    expect(headers["X-Request-Id"]).toBeTruthy();
  });

  it("omits the Authorization header when no token is stored", async () => {
    installMockAdapter(() => Promise.resolve(envelopeResponse({ ok: true })));

    await request.get("/public");

    const headers = capturedConfigs[0].headers;
    expect(headers.Authorization).toBeUndefined();
  });

  it("rejects with the envelope message for a non-zero code", async () => {
    installMockAdapter(() =>
      Promise.resolve({
        ...envelopeResponse(null),
        data: { code: 4001, message: "Invalid input", data: null },
      })
    );

    await expect(request.post("/failing")).rejects.toThrow("Invalid input");
  });

  it("rejects with a generic message when a non-zero code carries none", async () => {
    installMockAdapter(() =>
      Promise.resolve({
        ...envelopeResponse(null),
        data: { code: 5000, message: undefined, data: null },
      })
    );

    await expect(request.get("/failing")).rejects.toThrow("Request failed");
  });
});

describe("request error handling", () => {
  it("clears the token and redirects to /login on a 401", async () => {
    localStorage.setItem("accessToken", "tok-expired");
    const originalLocation = window.location;
    const replace = vi.fn();
    Object.defineProperty(window, "location", {
      configurable: true,
      writable: true,
      value: { ...originalLocation, replace },
    });
    vi.spyOn(console, "error").mockImplementation(() => undefined);

    try {
      installMockAdapter(() =>
        Promise.reject({
          response: { status: 401, data: { message: "Invalid Token" } },
          message: "Request failed with status code 401",
        })
      );

      await expect(request.get("/guarded")).rejects.toBeTruthy();
      expect(localStorage.getItem("accessToken")).toBeNull();
      expect(replace).toHaveBeenCalledWith("/login");
    } finally {
      Object.defineProperty(window, "location", {
        configurable: true,
        writable: true,
        value: originalLocation,
      });
    }
  });

  it("keeps the token for non-401 failures", async () => {
    localStorage.setItem("accessToken", "tok-still-valid");
    vi.spyOn(console, "error").mockImplementation(() => undefined);

    installMockAdapter(() =>
      Promise.reject({
        response: { status: 500, data: { message: "Server exploded" } },
        message: "Request failed with status code 500",
      })
    );

    await expect(request.get("/oops")).rejects.toBeTruthy();
    expect(localStorage.getItem("accessToken")).toBe("tok-still-valid");
  });
});
