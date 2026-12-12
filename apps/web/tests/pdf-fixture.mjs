// ASCII fixtures with their own xref table. The action and link are negative
// controls: a plain PDF canvas must not run scripts or navigate to either URL.
export const line = (x, y, text) => `BT /F1 16 Tf ${x} ${y} Td (${text}) Tj ET`;
const scan = "q 240 0 0 300 40 100 cm BI /W 1 /H 1 /CS /RGB /BPC 8 /F /AHx ID 5a7356> EI Q";
export function samplePdf({
  pages = [line(40, 540, "PrivatePdf-8237") + "\n" + line(40, 495, "Opening line"), line(40, 500, "SearchPdf-8237"), scan],
  protectedFile = false, size = "400 600",
} = {}) {
  const fixed = [
    '<< /Type /Catalog /Pages 2 0 R /OpenAction << /S /JavaScript /JS (app.alert\\(123\\)) >> >>',
    `<< /Type /Pages /Count ${pages.length} /Kids [${pages.map((_, n) => (6 + 2*n) + " 0 R").join(" ")}] >>`,
    "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    "<< /Type /Annot /Subtype /Link /Rect [30 520 220 560] /A << /S /URI /URI (https://example.invalid/PrivatePdf-8237) >> >>",
    `<< /Filter /Standard /V 1 /R 2 /P -4 /O <${"23".repeat(32)}> /U <${"45".repeat(32)}> >>`,
  ];
  const objects = [...fixed, ...pages.flatMap((contents, i) => [
    `<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${size}] /Resources << /Font << /F1 3 0 R >> >> /Annots [4 0 R] /Contents ${7+i*2} 0 R >>`,
    `<< /Length ${contents.length} >>\nstream\n${contents}\nendstream`,
  ])];
  let data = "%PDF-1.5\n";
  const refs = ["0000000000 65535 f "];
  for (const [index, object] of objects.entries()) {
    refs.push(String(data.length).padStart(10, "0") + " 00000 n ");
    data += `${index + 1} 0 obj\n${object}\nendobj\n`;
  }
  const trailer = protectedFile ? "/Encrypt 5 0 R /ID [<11223344> <11223344>]" : "";
  return Buffer.from(data + `xref\n0 ${refs.length}\n${refs.join("\n")}\ntrailer\n<< /Size ${refs.length} /Root 1 0 R ${trailer} >>\nstartxref\n${data.length}\n%%EOF\n`);
}
