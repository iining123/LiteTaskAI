import { describe, expect, it } from "vitest";

import { priorityLabel } from "./TaskBreakdownModal";

describe("priorityLabel", () => {
  it("labels each supported priority", () => {
    expect(priorityLabel("URGENT")).toBe("Urgent");
    expect(priorityLabel("HIGH")).toBe("High");
    expect(priorityLabel("LOW")).toBe("Low");
    expect(priorityLabel("MEDIUM")).toBe("Medium");
  });

  it("defaults to Medium for unknown values", () => {
    expect(priorityLabel("CRITICAL")).toBe("Medium");
    expect(priorityLabel(undefined)).toBe("Medium");
  });
});
