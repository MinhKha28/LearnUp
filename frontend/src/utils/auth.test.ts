import { describe, expect, it } from "vitest";

import { homePathForRole } from "@/utils/auth";

describe("homePathForRole", () => {
  it.each([
    ["ADMIN", "/admin"],
    ["ORGANIZER", "/organizer"],
    ["INSTRUCTOR", "/instructor"],
    ["LEARNER", "/learner"],
  ])("đưa vai trò %s về %s", (role, path) => {
    expect(homePathForRole(role)).toBe(path);
  });

  it.each([null, undefined, "", "GUEST", "admin"])("đưa vai trò không hợp lệ %j về trang chủ", (role) => {
    expect(homePathForRole(role)).toBe("/");
  });

  it.each(["constructor", "__proto__", "toString", "hasOwnProperty"])(
    "không lấy thuộc tính kế thừa %s làm đường dẫn",
    (role) => {
      expect(homePathForRole(role)).toBe("/");
    },
  );
});
