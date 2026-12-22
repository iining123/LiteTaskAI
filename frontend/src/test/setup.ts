import "@testing-library/jest-dom/vitest";

import { cleanup } from "@testing-library/react";
import { afterEach } from "vitest";

// Ant Design observes element size when rendering modals and input controls.
// jsdom does not provide ResizeObserver, so tests use a no-op implementation.
Object.defineProperty(globalThis, "ResizeObserver", {
  configurable: true,
  value: class ResizeObserverMock {
    disconnect() {}
    observe() {}
    unobserve() {}
  },
});

// jsdom logs a not-implemented warning for pseudo-element style queries.
// Ant Design only needs the element's computed style in these tests.
const getComputedStyle = window.getComputedStyle.bind(window);
window.getComputedStyle = (element) => getComputedStyle(element);

// Unmount any rendered components after each test so state does not leak
// between cases and window-level listeners are released.
afterEach(() => {
  cleanup();
});
