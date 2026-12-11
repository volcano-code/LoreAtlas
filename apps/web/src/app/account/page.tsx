import type { Metadata } from "next";
import { Account } from "@/components/account";

export const metadata: Metadata = { title: "我的账户" };
export default function AccountPage() { return <Account />; }
