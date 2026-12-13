#!/usr/bin/env node
/**
 * Emit PositionsCore.java from shared/sync/src/order.ts.
 * The Java file is generated. Edit order.ts, then run this script.
 * CI and the pre-push hook fail when a fresh emit differs from the checked-in file.
 */
import { readFileSync, writeFileSync, mkdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const sourcePath = join(root, "shared/sync/src/order.ts");
const outPath = join(root, "app/src/main/java/com/zetteldraw/penpoc/data/generated/PositionsCore.java");

const source = readFileSync(sourcePath, "utf8");

function fail(message) {
  console.error(`generate-positions: ${message}`);
  process.exit(1);
}

function functions(text) {
  const found = [];
  const re = /(?:export )?function (\w+)\((.*)\)(?:: ([^{]+))? \{/g;
  let match;
  while ((match = re.exec(text))) {
    const start = match.index + match[0].length;
    let depth = 1;
    let i = start;
    for (; i < text.length && depth; i++) {
      if (text[i] === "{") depth++;
      else if (text[i] === "}") depth--;
    }
    if (depth) fail(`unclosed function ${match[1]}`);
    found.push({
      name: match[1],
      params: match[2].trim(),
      returns: (match[3] || "void").trim(),
      body: text.slice(start, i - 1),
      exported: match[0].startsWith("export "),
    });
  }
  return found;
}

function javaType(ts) {
  const t = ts.replace(/\s+/g, " ").trim();
  if (t === "string") return "String";
  if (t === "number") return "int";
  if (t === "boolean" || t === "key is string") return "boolean";
  if (t === "void") return "void";
  if (t === "string | null" || t === "string | null | undefined") return "String";
  if (t.startsWith("Iterable<") || t.startsWith("readonly ")) return "String[]";
  fail(`unsupported type ${ts}`);
}

function javaParams(params) {
  if (!params) return "";
  return params.split(",").map((part) => {
    const [rawName, rawType] = part.split(":");
    const name = rawName.replace("?", "").trim();
    if (!rawType) fail(`parameter ${name} has no type`);
    return `${javaType(rawType)} ${name}`;
  }).join(", ");
}

const ARRAYS = new Set(["digs", "positions"]);

function translateExpr(expr) {
  let out = expr.trim().replace(/\s+\/\/.*$/, "");
  out = out.replace(/`([^`]*)`/g, (_, inner) => {
    const parts = inner.split(/\$\{([^}]+)\}/);
    const bits = [];
    for (let i = 0; i < parts.length; i++) {
      if (i % 2 === 0) {
        if (parts[i]) bits.push(JSON.stringify(parts[i]));
      } else bits.push(translateExpr(parts[i]));
    }
    return bits.length ? bits.join(" + ") : "\"\"";
  });
  out = out.replace(/String\.fromCharCode\(([^()]*(?:\([^()]*\)[^()]*)*)\)/g, "String.valueOf((char) ($1))");
  out = out.replace(/\b(\w+)\.charCodeAt\(0\)/g, "(int) $1.charAt(0)");
  out = out.replace(/\bDIGITS\[([^\]]+)\]/g, "String.valueOf(DIGITS.charAt($1))");
  out = out.replace(/\((\w+)\[(\w+)\] \?\? (\w+)\)/g, "($2 < $1.length() ? String.valueOf($1.charAt($2)) : $3)");
  out = out.replace(/\b(\w+)\[0\]/g, (_, name) => ARRAYS.has(name) ? `${name}[0]` : `String.valueOf(${name}.charAt(0))`);
  out = out.replace(/\b(\w+)\[(\w+)\]/g, (_, name, index) => ARRAYS.has(name) ? `${name}[${index}]` : `String.valueOf(${name}.charAt(${index}))`);
  out = out.replace(/\bDIGITS\.length\b/g, "DIGITS.length()");
  out = out.replace(/\b(\w+)\.length\b(?!\()/g, (_, name) => ARRAYS.has(name) ? `${name}.length` : `${name}.length()`);
  out = out.replace(/\b(\w+)\.slice\(([^,)]+)\)\.split\(""\)/g, "chars(sliceFrom($1, $2))");
  out = out.replace(/\b(\w+)\.slice\(([^,)]+),\s*-1\)/g, "sliceRange($1, $2, $1.length() - 1)");
  out = out.replace(/\b(\w+)\.slice\(([^,)]+),\s*([^,)]+)\)/g, "sliceRange($1, $2, $3)");
  out = out.replace(/\b(\w+)\.slice\(([^,)]+)\)/g, "sliceFrom($1, $2)");
  out = out.replace(/\b(\w+)\.split\(""\)/g, "chars($1)");
  out = out.replace(/([A-Za-z0-9_]+)\.join\(""\)/g, "String.join(\"\", $1)");
  out = out.replace(/Math\.round\(([^)]+)\)/g, "(int) Math.round($1)");
  out = out.replace(/\b(\w+) == null\b/g, "$1 == null");
  out = out.replace(/\b(\w+) != null\b/g, "$1 != null");
  out = out.replace(/throw new BadRequest\((.+)\)/g, "throw new IllegalArgumentException($1)");
  out = out.replace(/throw new Error\((.+)\)/g, "throw new IllegalArgumentException($1)");
  out = out.replace(/\berr instanceof Error \? err\.message : ("[^"]+")/g, "err.getMessage() != null ? err.getMessage() : $1");
  // String order. Leave numeric comparisons alone.
  out = out.replace(/\b([A-Za-z_]\w*) >= ([A-Za-z_]\w*|"[^"]*")(?![.\w])/g, "$1.compareTo($2) >= 0");
  out = out.replace(/\b([A-Za-z_]\w*) > ([A-Za-z_]\w*|"[^"]*")(?![.\w])/g, (all, left, right) => {
    if (/^\d/.test(right) || right.includes("length")) return all;
    return `${left}.compareTo(${right}) > 0`;
  });
  out = out.replace(/\b([A-Za-z_]\w*) < ([A-Za-z_]\w*|"[^"]*")(?![.\w])/g, (all, left, right) => {
    if (/^\d/.test(right) || right.includes("length")) return all;
    return `${left}.compareTo(${right}) < 0`;
  });
  out = out.replace(/\) === (String\.valueOf\([^)]*\))/g, ").equals($1)");
  out = out.replace(/(String\.valueOf\([^)]*\)) === (String\.valueOf\([^)]*\))/g, "$1.equals($2)");
  out = out.replace(/\b(\w+) === DIGITS\.length\(\)/g, "$1 == DIGITS.length()");
  out = out.replace(/\b(\w+) === (-?\d+)/g, "$1 == $2");
  out = out.replace(/\b([A-Za-z_]\w*) === ([A-Za-z_]\w*|"[^"]*"|SMALLEST_INTEGER|ZERO|LAST)/g, "$1.equals($2)");
  out = out.replace(/\b([A-Za-z_]\w*) !== ([A-Za-z_]\w*)/g, "!$1.equals($2)");
  out = out.replace(/!([A-Za-z_]\w*) \|\| /g, "($1 == null || $1.isEmpty()) || ");
  return out;
}

function translateBody(body) {
  const lines = body.split("\n");
  const out = [];
  for (const raw of lines) {
    const indent = raw.match(/^\s*/)[0].replace(/  /g, "    ");
    let line = raw.trim();
    if (!line) {
      out.push("");
      continue;
    }
    if (line.startsWith("//")) {
      out.push("        " + line);
      continue;
    }
    line = line.replace(/;$/, "").replace(/\s+\/\/.*$/, "");
    const pad = "        ";
    const local = line.match(/^(const|let) (\w+)(?:: ([^=]+))? = (.+)$/);
    if (local) {
      const type = local[3] ? javaType(local[3]) : infer(local[4]);
      out.push(`${pad}${type} ${local[2]} = ${translateTernary(local[4])};`);
      continue;
    }
    if (line.startsWith("return ")) {
      out.push(`${pad}return ${translateTernary(line.slice(7))};`);
      continue;
    }
    if (line === "return") {
      out.push(`${pad}return;`);
      continue;
    }
    if (line.startsWith("throw ")) {
      out.push(`${pad}${translateExpr(line)};`);
      continue;
    }
    const ifMatch = splitCall(line, "if ");
    if (ifMatch) {
      const cond = translateCond(ifMatch.cond);
      const rest = ifMatch.rest;
      if (rest === "{") out.push(`${pad}if (${cond}) {`);
      else out.push(`${pad}if (${cond}) ${translateStmt(rest)}`);
      continue;
    }
    if (line.startsWith("} else if ")) {
      const cond = line.slice("} else if (".length, line.lastIndexOf(")"));
      out.push(`${pad}} else if (${translateCond(cond)}) {`);
      continue;
    }
    if (line === "} else {") {
      out.push(`${pad}} else {`);
      continue;
    }
    const whileMatch = splitCall(line, "while ");
    if (whileMatch) {
      out.push(`${pad}while (${translateCond(whileMatch.cond)}) ${whileMatch.rest === "{" ? "{" : translateStmt(whileMatch.rest)}`);
      continue;
    }
    const forMatch = line.match(/^for \((.*); (.*); (.*)\) \{$/);
    if (forMatch) {
      const init = forMatch[1].replace(/^let /, "int ");
      out.push(`${pad}for (${init}; ${translateCond(forMatch[2])}; ${forMatch[3]}) {`);
      continue;
    }
    const forOf = line.match(/^for \(const (\w+) of (\w+)\) \{$/);
    if (forOf) {
      out.push(`${pad}for (String ${forOf[1]} : ${forOf[2]}) {`);
      continue;
    }
    if (line === "try {" || line === "} catch {" || line.startsWith("} catch (")) {
      if (line.startsWith("} catch (")) out.push(`${pad}} catch (RuntimeException err) {`);
      else if (line === "} catch {") out.push(`${pad}} catch (RuntimeException ignored) {`);
      else out.push(`${pad}try {`);
      continue;
    }
    if (line === "}" || line === "};") {
      out.push(`${pad}}`);
      continue;
    }
    if (line === "continue" || line === "break") {
      out.push(`${pad}${line};`);
      continue;
    }
    if (line === "else {") {
      out.push(`${pad}else {`);
      continue;
    }
    if (line === "} else {") {
      out.push(`${pad}} else {`);
      continue;
    }
    out.push(`${pad}${translateStmt(line)}`);
  }
  return out.join("\n");
}

function infer(expr) {
  const e = expr.trim();
  if (e === "true" || e === "false" || e.startsWith("!")) return "boolean";
  if (e.includes("fromCharCode")) return "String";
  if (/^-?\d+$/.test(e) || e.includes("charCodeAt") || e.includes("indexOf") || e.startsWith("integerLength") || /\.length$/.test(e)) return "int";
  if (e.includes("split(")) return "String[]";
  return "String";
}

function translateCond(cond) {
  let out = translateExpr(cond);
  out = out.replace(/\b(\w+) && /g, (all, name) => {
    if (["carry", "borrow"].includes(name)) return all;
    if (["b", "a"].includes(name)) return `${name} != null && !${name}.isEmpty() && `;
    return all;
  });
  // `if (b)` already handled by callers that pass a bare name.
  if (/^[A-Za-z_]\w*$/.test(cond.trim()) && !["carry", "borrow"].includes(cond.trim())) {
    out = `${cond.trim()} != null && !${cond.trim()}.isEmpty()`;
  }
  out = out.replace(/\b(\w+) \? /g, "$1 != null && !$1.isEmpty() ? ");
  return out;
}

function translateTernary(expr) {
  const q = expr.indexOf(" ? ");
  if (q < 0) return translateExpr(expr);
  const cond = expr.slice(0, q);
  const rest = expr.slice(q + 3);
  const colon = rest.lastIndexOf(" : ");
  if (colon < 0) return translateExpr(expr);
  const yes = rest.slice(0, colon);
  const no = rest.slice(colon + 3);
  const rendered = translateCond(cond);
  return `(${rendered} ? ${translateTernary(yes)} : ${translateTernary(no)})`;
}

function splitCall(line, prefix) {
  if (!line.startsWith(prefix + "(")) return null;
  let depth = 0;
  for (let i = prefix.length; i < line.length; i++) {
    if (line[i] === "(") depth++;
    else if (line[i] === ")") {
      depth--;
      if (depth === 0) {
        const rest = line.slice(i + 1).trim();
        if (!rest) return null;
        return { cond: line.slice(prefix.length + 1, i), rest };
      }
    }
  }
  return null;
}

function translateStmt(stmt) {
  let line = stmt.trim().replace(/;$/, "");
  const assign = line.match(/^(\w+) = (.+)$/);
  if (assign) return `${assign[1]} = ${translateTernary(assign[2])};`;
  const indexAssign = line.match(/^(\w+)\[(.+)\] = (.+)$/);
  if (indexAssign) return `${indexAssign[1]}[${translateExpr(indexAssign[2])}] = ${translateExpr(indexAssign[3])};`;
  const inc = line.match(/^(\w+)\+\+$/);
  if (inc) return `${inc[1]}++;`;
  const dec = line.match(/^(\w+)--$/);
  if (dec) return `${dec[1]}--;`;
  const plus = line.match(/^(\w+) \+= (.+)$/);
  if (plus) return `${plus[1]} += ${translateExpr(plus[2])};`;
  if (line.startsWith("return ")) return `return ${translateTernary(line.slice(7))};`;
  return `${translateTernary(line)};`;
}

const digits = source.match(/const DIGITS = "([^"]+)";/);
if (!digits) fail("DIGITS constant missing");

const fns = functions(source);
const wanted = [
  "integerLength",
  "integerPart",
  "validateOrderKey",
  "midpoint",
  "incrementInteger",
  "decrementInteger",
  "assertWritablePosition",
  "isOrderKey",
  "lastOrderKey",
  "orderNeighbor",
  "positionBetween",
  "positionBetweenOrThrow",
];
for (const name of wanted) {
  if (!fns.some((fn) => fn.name === name)) fail(`order.ts is missing ${name}`);
}

const methods = fns.filter((fn) => wanted.includes(fn.name)).map((fn) => {
  const ret = fn.name === "isOrderKey" ? "boolean" : javaType(fn.returns);
  const vis = fn.exported || fn.name === "positionBetween" || fn.name === "isOrderKey" ? "public" : "private";
  const params = fn.name === "assertWritablePosition"
    ? "String position, String stored"
    : fn.name === "orderNeighbor"
      ? "String[] positions, int from, int dir"
      : javaParams(fn.params);
  return `    ${vis} static ${ret} ${fn.name}(${params}) {\n${translateBody(fn.body)}\n    }`;
}).join("\n\n");

const java = `package com.zetteldraw.penpoc.data.generated;

/**
 * Generated from shared/sync/src/order.ts by scripts/generate-positions.mjs.
 * Do not edit. Change order.ts and regenerate.
 *
 * Order keys sort by plain byte order, so SQLite BINARY and Postgres COLLATE "C"
 * agree with String.compareTo. A bad key throws IllegalArgumentException.
 * isOrderKey is false for stored junk such as zzzz-stress-b and does not throw.
 */
public final class PositionsCore {
    static final String DIGITS = "${digits[1]}";
    private static final String ZERO = String.valueOf(DIGITS.charAt(0));
    private static final String LAST = String.valueOf(DIGITS.charAt(DIGITS.length() - 1));
    private static final String SMALLEST_INTEGER = "A" + ZERO.repeat(26);

    private PositionsCore() {}

    private static String[] chars(String text) {
        String[] out = new String[text.length()];
        for (int i = 0; i < text.length(); i++) out[i] = String.valueOf(text.charAt(i));
        return out;
    }

    /** JS slice: a start past the end is the empty string, not an exception. */
    private static String sliceFrom(String text, int start) {
        if (start < 0) start = 0;
        return start >= text.length() ? "" : text.substring(start);
    }

    private static String sliceRange(String text, int start, int end) {
        if (start < 0) start = 0;
        if (end < 0) end = 0;
        if (end > text.length()) end = text.length();
        if (start > end) start = end;
        return text.substring(start, end);
    }

${methods}
}
`;

mkdirSync(dirname(outPath), { recursive: true });
writeFileSync(outPath, java);
console.log(`wrote ${outPath}`);
