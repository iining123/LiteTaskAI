import request from "../utils/request";

/** Authentication API client: login, registration, and the current user. */

export type LoginParams = {
  email: string;
  password: string;
};

export type RegisterParams = {
  displayName: string;
  email: string;
  password: string;
};

export type AuthTokens = {
  accessToken: string;
  refreshToken?: string;
};

/** Logs a user in and returns the session tokens. */
export const login = (data: LoginParams) => {
  return request.post("/auth/login", data) as Promise<AuthTokens>;
};

/** Registers a new account and returns the session tokens. */
export const register = (data: RegisterParams) => {
  return request.post("/auth/register", data) as Promise<AuthTokens>;
};

/** Returns the currently authenticated user's identity. */
export const getCurrentUser = () => {
  return request.get("/auth/me");
};
