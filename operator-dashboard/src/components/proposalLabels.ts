import type { Action, Proposal } from "../api/week4";

export const proposalReference = (id: string) =>
  id
    .replace(/^proposal_/, "")
    .slice(-8)
    .toUpperCase();
const count = (n: number) => `${n} vehicle${n === 1 ? "" : "s"}`;
export function proposalSummary(proposal: Proposal) {
  const charge = new Set(
    proposal.actions.filter((a) => a.type === "CHARGE").map((a) => a.vehicleId),
  ).size;
  const move = new Set(
    proposal.actions
      .filter((a) => a.type === "REDISTRIBUTE")
      .flatMap((a) => a.vehicleIds ?? []),
  ).size;
  return [
    charge ? `Charge ${count(charge)}` : "",
    move ? `Relocate ${count(move)}` : "",
  ]
    .filter(Boolean)
    .join(" · ");
}
// Make planner identifiers readable without inventing an area-to-zone mapping.
export const areaLabel = (id?: string) =>
  id
    ? `Area ${id.replace(/^area_/, "").replaceAll("_", " ")}`
    : "Unspecified area";
export function actionSummary(action: Action, labels: Map<string, string>) {
  const vehicle = (id: string) => labels.get(id) ?? id;
  return action.type === "CHARGE"
    ? `Charge ${vehicle(action.vehicleId!)} to ${action.targetBatteryPercent}% battery in ${areaLabel(action.currentAreaId)}.`
    : `Move ${(action.vehicleIds ?? []).map(vehicle).join(", ")} from ${areaLabel(action.sourceAreaId)} to ${areaLabel(action.targetAreaId)}.`;
}
export const proposalStatus = {
  PENDING_APPROVAL: "Awaiting decision",
  APPROVED: "Approved",
  REJECTED: "Rejected",
};
