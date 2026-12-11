// The generated server reads HOSTNAME. Avoid inheriting a container machine name
// that would make a locally started instance inaccessible over localhost.
process.env.HOSTNAME = process.env.LOREATLAS_WEB_HOST ?? "0.0.0.0";
await import("../.next/standalone/server.js");
