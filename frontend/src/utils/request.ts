import axios from "axios";
import { API_BASE_URL } from "../config/api";

/**
 * Shared axios instance for all REST API calls.
 *
 * A request interceptor attaches the access token and a per-request id, and a
 * response interceptor unwraps the standard `{ code, message, data }` envelope
 * so callers receive `data` directly (or a rejected promise on a non-zero code).
 */
const request = axios.create({
  baseURL: API_BASE_URL,
  timeout: 10000,
});

// Request interceptor: attach the bearer token and a request id for tracing.
request.interceptors.request.use(
  (config) => {
    const token = localStorage.getItem("accessToken");

    if (token) {
      config.headers.Authorization = `Bearer ${token}`;
    }

    config.headers['X-Request-Id'] = crypto.randomUUID?.() ?? `${Date.now()}`;

    return config;
  },
  (error) => {
    return Promise.reject(error);
  }
);

// Response interceptor: unwrap the envelope and handle expired sessions.
request.interceptors.response.use(
  (response) => {
    const res = response.data;

    if (res.code !== 0) {
      return Promise.reject(new Error(res.message || "Request failed"));
    }

    return res.data;
  },
  (error) => {
    console.error("Request error:", error);
    const message =
      error.response?.data?.message ||
      error.response?.data?.error ||
      error.message;

    // An invalid/expired token means the session is over: clear it and send
    // the user back to the login page (unless they are already there).
    if (error.response?.status === 401 || message === "Invalid Token") {
      localStorage.removeItem("accessToken");

      if (window.location.pathname !== "/login") {
        window.location.replace("/login");
      }
    }

    return Promise.reject(error);
  }
);

export default request;
