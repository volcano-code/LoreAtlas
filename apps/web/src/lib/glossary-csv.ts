type Row={ original:string; translation:string; universe:string|null };

function cell(value:string) {
  // A quoted CSV cell can still be evaluated as a spreadsheet expression.
  const prefix=/^\s*[=+@\-＝＋＠－]|^[\t\r\n]/u.test(value) ? "'" : "";
  return '"' + prefix + value.replaceAll('"','""') + '"';
}
export function exportTerms(terms:Row[]) {
  return "\ufefforiginal,translation,universe\r\n"+terms.map(row=>
    [row.original,row.translation,row.universe??""].map(cell).join(",")+"\r\n").join("");
}

export function saveText(filename:string, content:string, csv=false) {
  const file = new Blob([content], {type:(csv?"text/csv":"text/plain")+";charset=utf-8"});
  const link=document.createElement("a");
  link.download=filename;
  link.href=URL.createObjectURL(file);
  link.click();
  setTimeout(()=>URL.revokeObjectURL(link.href),30_000);
}
