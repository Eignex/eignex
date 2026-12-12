import type { JsonObject, JsonValue } from "./generated/model.js";
import type { ModelDescription, Proposal } from "./api.js";

/** How a model packs a decision into a ticket, as `getModel` returns it. */
export interface TicketLayout {
    version: number;
    check: number;
    columns: TicketColumn[];
}

/** One packed value: its name under `values`, `given` or `inputs`, its type and its role. */
export interface TicketColumn {
    name: string;
    type: "bool" | "int" | "nominal" | "float" | "integer" | "real";
    /** `chosen` columns are under `given` or `values`, as the ticket says. */
    role: "value" | "given" | "input" | "chosen";
    min?: number;
    max?: number;
    labels?: string[];
}

const VERSION = 1;
const BASE62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
const BLOCK = 32;

// Digits per block of 1..32 bytes: the fewest whose range covers the bytes, strictly increasing.
const LENGTHS: number[] = (() => {
    const lengths: number[] = [];
    for (let bytes = 1; bytes <= BLOCK; bytes++) {
        let digits = 0;
        let range = 1n;
        const needed = 1n << BigInt(bytes * 8);
        while (range < needed) {
            range *= 62n;
            digits++;
        }
        lengths.push(Math.max(digits, (lengths.at(-1) ?? 0) + 1));
    }
    return lengths;
})();

/** Base62 text to bytes, as kencode's `Base62` encodes them. */
export function decodeBase62(text: string): Uint8Array {
    const full = LENGTHS[BLOCK - 1];
    const lastLength = text.length % full;
    const lastBytes = lastLength === 0 ? 0 : LENGTHS.indexOf(lastLength) + 1;
    if (lastLength !== 0 && lastBytes === 0) throw new Error(`invalid encoded length: ${text.length}`);
    const blocks = Math.floor(text.length / full);
    const output = new Uint8Array(blocks * BLOCK + lastBytes);
    const block = (start: number, length: number, offset: number, bytes: number) => {
        let value = 0n;
        for (let i = start; i < start + length; i++) {
            const digit = BASE62.indexOf(text[i]);
            if (digit < 0) throw new Error(`invalid Base62 character '${text[i]}'`);
            value = value * 62n + BigInt(digit);
        }
        for (let i = bytes - 1; i >= 0; i--) {
            output[offset + i] = Number(value & 0xffn);
            value >>= 8n;
        }
    };
    for (let i = 0; i < blocks; i++) block(i * full, full, i * BLOCK, BLOCK);
    if (lastLength !== 0) block(blocks * full, lastLength, blocks * BLOCK, lastBytes);
    return output;
}

class Bits {
    private position = 0;

    constructor(private readonly bytes: Uint8Array) {}

    read(width: number): bigint {
        if (this.position + width > this.bytes.length * 8) throw new Error("truncated ticket");
        let value = 0n;
        for (let i = 0; i < width; i++, this.position++) {
            const bit = (this.bytes[this.position >> 3] >> (7 - (this.position & 7))) & 1;
            value = (value << 1n) | BigInt(bit);
        }
        return value;
    }

    varint(): bigint {
        let value = 0n;
        for (let shift = 0n; ; shift += 7n) {
            if (shift >= 1n << 16n) throw new Error("oversized ticket integer");
            const byte = this.read(8);
            value |= (byte & 0x7fn) << shift;
            if ((byte & 0x80n) === 0n) return value;
        }
    }

    double(): number {
        const view = new DataView(new ArrayBuffer(8));
        view.setBigUint64(0, this.read(64));
        return view.getFloat64(0);
    }

    text(): string {
        const length = Number(this.varint());
        if (length > this.bytes.length) throw new Error("truncated ticket");
        const bytes = new Uint8Array(length);
        for (let i = 0; i < length; i++) bytes[i] = Number(this.read(8));
        return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
    }

    finish(): void {
        const rest = this.bytes.length * 8 - this.position;
        if (rest >= 8 || (rest > 0 && this.read(rest) !== 0n)) throw new Error("trailing ticket data");
    }
}

const bitsFor = (largest: bigint): number => largest.toString(2).length - (largest === 0n ? 1 : 0);

// Integers beyond 2^53 stay exact as decimal strings.
const integer = (value: bigint): JsonValue =>
    value >= BigInt(Number.MIN_SAFE_INTEGER) && value <= BigInt(Number.MAX_SAFE_INTEGER) ? Number(value) : value.toString();

function value(bits: Bits, column: TicketColumn): JsonValue {
    switch (column.type) {
        case "bool":
            return bits.read(1) === 1n;
        case "int": {
            const min = BigInt(column.min!);
            const max = BigInt(column.max!);
            const decoded = min + bits.read(bitsFor(max - min));
            if (decoded > max) throw new Error(`'${column.name}' outside its bounds`);
            return integer(decoded);
        }
        case "nominal": {
            const labels = column.labels!;
            const index = Number(bits.read(bitsFor(BigInt(labels.length - 1))));
            if (index >= labels.length) throw new Error(`'${column.name}' has no such label`);
            return labels[index];
        }
        case "float":
            return bits.double();
        case "integer": {
            const zigzag = bits.varint();
            return integer(zigzag & 1n ? -((zigzag + 1n) >> 1n) : zigzag >> 1n);
        }
        case "real": {
            const tag = bits.read(2);
            if (tag === 0n) return bits.double();
            if (tag === 1n) return bits.text();
            if (tag === 2n) {
                const approximation = bits.double();
                return { exact: JSON.parse(bits.text()) as JsonValue, approximation: Number.isNaN(approximation) ? null : approximation };
            }
            throw new Error(`unknown real tag for '${column.name}'`);
        }
        default:
            throw new Error(`unknown column type '${(column as TicketColumn).type}'`);
    }
}

/**
 * The decision in `ticket`, as the proposal or recommendation the model made, read with the
 * model's layout or the layout itself. Throws on a malformed ticket or one from another model.
 */
export function decodeTicket(ticket: string, model: ModelDescription | TicketLayout): Proposal {
    const layout = "columns" in model ? model : model.ticket;
    if (!layout) throw new Error("this model makes no tickets");
    if (layout.version !== VERSION) throw new Error(`unsupported ticket layout version ${layout.version}`);
    const bits = new Bits(decodeBase62(ticket));
    if (bits.read(8) !== BigInt(layout.version)) throw new Error("unsupported ticket version");
    if (bits.read(16) !== BigInt(layout.check)) throw new Error("the ticket belongs to another model");
    const id = bits.read(1) === 1n ? integer(bits.varint()) : undefined;
    const gave = new Map(layout.columns.filter((it) => it.role === "chosen").map((it) => [it.name, bits.read(1) === 1n]));
    const values: JsonObject = {};
    const given: JsonObject = {};
    const inputs: JsonObject = {};
    for (const column of layout.columns) {
        const target = column.role === "value" ? values
            : column.role === "given" ? given
            : column.role === "input" ? inputs
            : gave.get(column.name) ? given : values;
        target[column.name] = value(bits, column);
    }
    bits.finish();
    const proposal: Proposal = { values, given };
    if (id !== undefined) proposal.id = id as number;
    if (Object.keys(inputs).length > 0) proposal.inputs = inputs;
    return proposal;
}
