import type { AdminSubscriptionStatus } from "@/types/organization.types";
import { MATERIAL_TYPE_LABELS } from "@/utils/learner.labels";
import { lookupOwn } from "@/utils/lookup.own";
import { subscriptionStatusViewVi } from "@/utils/organization.detail.view";

export const materialTypeText = (type: string): string =>
  lookupOwn(MATERIAL_TYPE_LABELS, type, "Chưa xác định");

const fileStatusLabels: Record<string, string> = {
  Pending: "Chờ xử lý",
  Ready: "Sẵn sàng",
};

export const materialFileStatusText = (status: string): string =>
  lookupOwn(fileStatusLabels, status, "Chưa xác định");

export const uploadSubscriptionStatusText = (status: string | null): string => {
  const { label } = subscriptionStatusViewVi(status as AdminSubscriptionStatus | null);
  return !status || label === "Không xác định" ? "Chưa xác định" : label;
};
