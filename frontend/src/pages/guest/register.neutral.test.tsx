// @vitest-environment jsdom-native
import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { afterEach, beforeAll, describe, expect, it, vi } from "vitest";

vi.mock("@/services/axios.customize", () => ({ tenantAxios: {}, default: {} }));
vi.mock("@/services/organization.service", async (importOriginal) => ({
  ...(await importOriginal<typeof import("@/services/organization.service")>()),
  createRegistrationAPI: vi.fn(),
  getSubscriptionPlansAPI: vi.fn(),
}));
import * as api from "@/services/organization.service";
import RegisterPage from "./register";

const plan = {
  id: "01900000-0000-7000-8000-00000000p001",
  name: "Basic",
  price: 1000000,
  durationDays: 30,
  maxLearners: 50,
  maxInstructors: 5,
  maxCourseChains: 10,
  maxStorageBytes: 1073741824,
};

beforeAll(() => {
  window.matchMedia =
    window.matchMedia ||
    ((query: string) =>
      ({
        matches: false,
        media: query,
        onchange: null,
        addListener() {},
        removeListener() {},
        addEventListener() {},
        removeEventListener() {},
        dispatchEvent: () => false,
      }) as unknown as MediaQueryList);
  window.scrollTo = () => {};
});
afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

const submitOrganizer = (email: string) => {
  render(
    <MemoryRouter
      initialEntries={[{ pathname: "/register/organizer", state: { plan } }]}
    >
      <Routes>
        <Route path="/register/:screen?" element={<RegisterPage />} />
      </Routes>
    </MemoryRouter>,
  );
  fireEvent.change(screen.getByLabelText("Họ và tên"), {
    target: { value: "Nguyễn Lan" },
  });
  fireEvent.change(screen.getByLabelText("Địa chỉ email"), {
    target: { value: email },
  });
  fireEvent.change(screen.getByLabelText("Mật khẩu"), {
    target: { value: "Matkhau@123" },
  });
  fireEvent.click(screen.getByRole("button", { name: "Tạo đăng ký" }));
};

describe("UC02 phản hồi trung tính khi email đã có tài khoản (BR-12)", () => {
  it("202 chuyển sang màn nhập mã, và gợi ý ở đó có nhắc trường hợp email đã có tài khoản", async () => {
    vi.mocked(api.createRegistrationAPI).mockResolvedValue({
      statusCode: 202,
      data: { email: "lan@abc.vn", otpTtlMinutes: 10, message: "ok" },
    } as never);
    submitOrganizer("lan@abc.vn");

    await screen.findByText(
      "Nếu email này đã có tài khoản LearnUP, chúng tôi gửi hướng dẫn đăng nhập thay cho mã.",
    );
    expect(api.createRegistrationAPI).toHaveBeenCalledTimes(1);
    expect(screen.queryByText(/đã được sử dụng/)).toBeNull();
  });

  it("không bao giờ báo email đã được dùng, kể cả khi backend cũ còn trả 409", async () => {
    vi.mocked(api.createRegistrationAPI).mockResolvedValue({
      statusCode: 409,
      error: {
        code: "EMAIL_ALREADY_USED",
        message: "Email đã được sử dụng cho một tài khoản khác.",
      },
    } as never);
    submitOrganizer("lan@abc.vn");

    await waitFor(() => expect(api.createRegistrationAPI).toHaveBeenCalled());
    await screen.findByText(
      "Một số thông tin đăng ký chưa hợp lệ. Hãy kiểm tra lại rồi thử lại.",
    );
    expect(screen.queryByText(/đã được sử dụng/)).toBeNull();
    expect(screen.queryByText(/đã được một tài khoản khác sử dụng/)).toBeNull();
    expect(screen.queryByText(/tài khoản LearnUP đang hoạt động/)).toBeNull();
  });
});
