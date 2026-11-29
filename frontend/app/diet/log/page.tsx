import DietSystem from "../DietSystem";
import { isDietDate } from "@/lib/diet/model";

export default async function Page({ searchParams }: { searchParams: Promise<{ date?: string | string[] }> }) {
  const { date } = await searchParams;
  return <DietSystem initialDate={typeof date === "string" && isDietDate(date) ? date : undefined}/>;
}
