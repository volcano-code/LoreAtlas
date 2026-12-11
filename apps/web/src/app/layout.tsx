import type { Metadata } from "next";
import { ShelfProvider } from "@/components/shelf-provider";
import { AuthProvider } from "@/components/auth-provider";
import { Shell } from "@/components/shell";
import "./globals.css";
export const metadata: Metadata = { title: { default: "LoreAtlas · 战锤阅读档案", template: "%s · LoreAtlas" }, description: "探索战锤小说、人物与派系，核实中文版本，整理属于你的阅读书单。", icons: { icon: "/icon.svg" } };
export default function RootLayout({ children }: { children: React.ReactNode }) { return <html lang="zh-CN"><body><AuthProvider><ShelfProvider><Shell>{children}</Shell></ShelfProvider></AuthProvider></body></html>; }
