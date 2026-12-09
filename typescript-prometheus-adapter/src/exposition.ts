export type FamilyType = 'counter' | 'gauge' | 'histogram' | 'summary' | 'untyped';

export interface Sample {
  /** Full sample name, including any suffix such as _bucket, _sum, _count or _total. */
  name: string;
  labels: Record<string, string>;
  value: number;
}

export interface MetricFamily {
  name: string;
  type: FamilyType;
  samples: Sample[];
}

const NAME_START = /[a-zA-Z_:]/;
const NAME_CHAR = /[a-zA-Z0-9_:]/;
const SUFFIXES = ['_bucket', '_sum', '_count', '_total', '_created', '_gcount', '_gsum', '_info'];

function toFamilyType(type: string): FamilyType {
  switch (type) {
    case 'counter':
    case 'gauge':
    case 'histogram':
    case 'summary':
      return type;
    default:
      // OpenMetrics gaugehistogram, info, stateset and unknown are all sent as their current value.
      return 'untyped';
  }
}

function parseValue(token: string): number {
  switch (token) {
    case '+Inf':
    case 'Inf':
      return Infinity;
    case '-Inf':
      return -Infinity;
    case 'NaN':
      return NaN;
    default:
      return token === '' ? NaN : Number(token);
  }
}

/** Parses `name{k="v",...} value [timestamp]`; returns null for lines it can't read. */
function parseSampleLine(line: string): Sample | null {
  let i = 0;
  if (!NAME_START.test(line[0] ?? '')) return null;
  while (i < line.length && NAME_CHAR.test(line[i])) i++;
  const name = line.slice(0, i);
  const labels: Record<string, string> = {};

  if (line[i] === '{') {
    i++;
    for (;;) {
      while (line[i] === ' ' || line[i] === ',') i++;
      if (line[i] === '}') {
        i++;
        break;
      }
      const keyStart = i;
      while (i < line.length && NAME_CHAR.test(line[i])) i++;
      const key = line.slice(keyStart, i);
      while (line[i] === ' ') i++;
      if (!key || line[i] !== '=') return null;
      i++;
      while (line[i] === ' ') i++;
      if (line[i] !== '"') return null;
      i++;
      let value = '';
      for (;;) {
        if (i >= line.length) return null;
        const c = line[i++];
        if (c === '"') break;
        if (c === '\\') {
          const next = line[i++];
          value += next === 'n' ? '\n' : next ?? '';
        } else {
          value += c;
        }
      }
      labels[key] = value;
    }
  }

  // Value is the next token; anything after it (timestamp, OpenMetrics exemplar) is ignored.
  const rest = line.slice(i).trim();
  const valueToken = rest.split(/\s+/)[0] ?? '';
  return { name, labels, value: parseValue(valueToken) };
}

/** Parses the Prometheus text exposition format (and the OpenMetrics subset apps commonly emit). */
export function parseExposition(text: string): MetricFamily[] {
  const families = new Map<string, MetricFamily>();
  const declaredTypes = new Map<string, FamilyType>();

  const getFamily = (sampleName: string): MetricFamily => {
    let familyName = sampleName;
    if (!declaredTypes.has(sampleName)) {
      const suffix = SUFFIXES.find((s) => sampleName.endsWith(s) && declaredTypes.has(sampleName.slice(0, -s.length)));
      if (suffix) familyName = sampleName.slice(0, -suffix.length);
    }
    let family = families.get(familyName);
    if (!family) {
      family = { name: familyName, type: declaredTypes.get(familyName) ?? 'untyped', samples: [] };
      families.set(familyName, family);
    }
    return family;
  };

  for (const rawLine of text.split('\n')) {
    const line = rawLine.trim();
    if (!line) continue;
    if (line.startsWith('#')) {
      const parts = line.split(/\s+/);
      if (parts[1] === 'TYPE' && parts[2] && parts[3]) declaredTypes.set(parts[2], toFamilyType(parts[3]));
      if (parts[1] === 'EOF') break;
      continue;
    }
    const sample = parseSampleLine(line);
    if (sample) getFamily(sample.name).samples.push(sample);
  }
  return [...families.values()];
}
