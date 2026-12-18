import type { Attempt, Point, Result } from "./types";

export const positionCoordinates = (point: Pick<Point, "latitude" | "longitude">): [number, number] => [point.latitude, point.longitude];
export const position = positionCoordinates;
export const time = (stamp: string) => new Date(stamp).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
export const displayStatus = (status: string) => status.charAt(0) + status.slice(1).toLowerCase();
export const resultOf = (attempt: Attempt) => attempt.result ? JSON.parse(attempt.result) as Result : undefined;

export function Status({ value }: {value: string}) {
  return <span className={"status " + value.toLowerCase()}><i />{displayStatus(value)}</span>;
}
