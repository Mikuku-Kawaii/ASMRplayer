import { dayString, today } from "./daily";
import "./daily.css";

export function DailyDate({ day = today() }: { day?: number }) {
  const [, month, date] = dayString(day).split("-");
  return <span className="dr-date" aria-hidden="true"><span className="dr-month">{Number(month)} 月</span><strong>{date}</strong></span>;
}
