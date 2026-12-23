import type { Metadata } from "next";
import { TrainingLog } from "./TrainingLog";
import "./training.css";

export const metadata: Metadata = { title: "운동 LOG" };

export default function TrainingLogPage() {
  return <TrainingLog />;
}
