import type { NextConfig } from "next";

const catalogue = process.env.CATALOGUE_API_URL ?? "http://127.0.0.1:18080";
const agent = process.env.AGENT_API_URL ?? "http://127.0.0.1:18081";

const config: NextConfig = {
  output: "standalone",
  outputFileTracingRoot: process.cwd(),
  turbopack: { root: process.cwd() },
  poweredByHeader: false,
  async rewrites() {
    return [
      { source: "/api/v1/:path*", destination: `${catalogue}/api/v1/:path*` },
      { source: "/agent/v1/:path*", destination: `${agent}/v1/:path*` },
    ];
  },
  async headers() {
    return [{ source: "/:path*", headers: [
      { key: "X-Content-Type-Options", value: "nosniff" },
      { key: "Referrer-Policy", value: "strict-origin-when-cross-origin" },
      { key: "X-Frame-Options", value: "DENY" },
      { key: "Permissions-Policy", value: "camera=(), microphone=(), geolocation=()" },
    ] }];
  },
};
export default config;
