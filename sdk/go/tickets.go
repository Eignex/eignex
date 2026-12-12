package eignex

import (
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"math/big"
	"strings"
	"unicode/utf8"
)

// TicketLayout says how a model packs a decision into a ticket.
type TicketLayout struct {
	Version int            `json:"version"`
	Check   int            `json:"check"`
	Columns []TicketColumn `json:"columns"`
}

// TicketColumn is one packed value: its name under values, given or inputs, its type and its role.
type TicketColumn struct {
	Name string `json:"name"`
	// Type is bool, int, nominal, float, integer or real.
	Type string `json:"type"`
	// Role is value, given, input, or chosen when the ticket says whether the caller gave it.
	Role   string   `json:"role"`
	Min    *int64   `json:"min,omitempty"`
	Max    *int64   `json:"max,omitempty"`
	Labels []string `json:"labels,omitempty"`
}

const (
	ticketVersion = 1
	base62        = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
	blockBytes    = 32
)

// Digits per block of 1..32 bytes: the fewest whose range covers the bytes, strictly increasing.
var blockLengths = func() []int {
	lengths := make([]int, blockBytes)
	for size := 1; size <= blockBytes; size++ {
		needed := new(big.Int).Lsh(big.NewInt(1), uint(8*size))
		span, digits := big.NewInt(1), 0
		for span.Cmp(needed) < 0 {
			span.Mul(span, big.NewInt(62))
			digits++
		}
		if size > 1 && digits <= lengths[size-2] {
			digits = lengths[size-2] + 1
		}
		lengths[size-1] = digits
	}
	return lengths
}()

// DecodeBase62 turns Base62 text into bytes, as kencode's Base62 encodes them.
func DecodeBase62(text string) ([]byte, error) {
	full := blockLengths[blockBytes-1]
	blocks, last := len(text)/full, len(text)%full
	lastBytes := 0
	if last != 0 {
		for i, length := range blockLengths {
			if length == last {
				lastBytes = i + 1
			}
		}
		if lastBytes == 0 {
			return nil, fmt.Errorf("invalid encoded length: %d", len(text))
		}
	}
	out := make([]byte, 0, blocks*blockBytes+lastBytes)
	block := func(digits string, size int) error {
		value := new(big.Int)
		for _, char := range digits {
			digit := strings.IndexRune(base62, char)
			if digit < 0 {
				return fmt.Errorf("invalid Base62 character %q", char)
			}
			value.Mul(value, big.NewInt(62)).Add(value, big.NewInt(int64(digit)))
		}
		// Like kencode, keep the block's low bytes.
		decoded := make([]byte, size)
		raw := value.Bytes()
		if len(raw) > size {
			raw = raw[len(raw)-size:]
		}
		copy(decoded[size-len(raw):], raw)
		out = append(out, decoded...)
		return nil
	}
	for i := 0; i < blocks; i++ {
		if err := block(text[i*full:(i+1)*full], blockBytes); err != nil {
			return nil, err
		}
	}
	if last != 0 {
		if err := block(text[blocks*full:], lastBytes); err != nil {
			return nil, err
		}
	}
	return out, nil
}

type bits struct {
	data     []byte
	position int
}

var errTruncated = errors.New("truncated ticket")

func (b *bits) read(width int) (uint64, error) {
	if b.position+width > len(b.data)*8 {
		return 0, errTruncated
	}
	var value uint64
	for i := 0; i < width; i++ {
		bit := (b.data[b.position>>3] >> (7 - b.position&7)) & 1
		value = value<<1 | uint64(bit)
		b.position++
	}
	return value, nil
}

func (b *bits) varint() (*big.Int, error) {
	value := new(big.Int)
	for shift := uint(0); ; shift += 7 {
		if shift >= 1<<16 {
			return nil, errors.New("oversized ticket integer")
		}
		octet, err := b.read(8)
		if err != nil {
			return nil, err
		}
		value.Or(value, new(big.Int).Lsh(big.NewInt(int64(octet&0x7f)), shift))
		if octet&0x80 == 0 {
			return value, nil
		}
	}
}

func (b *bits) double() (float64, error) {
	raw, err := b.read(64)
	return math.Float64frombits(raw), err
}

func (b *bits) text() (string, error) {
	length, err := b.varint()
	if err != nil {
		return "", err
	}
	if !length.IsInt64() || length.Int64() > int64(len(b.data)) {
		return "", errTruncated
	}
	out := make([]byte, length.Int64())
	for i := range out {
		value, err := b.read(8)
		if err != nil {
			return "", err
		}
		out[i] = byte(value)
	}
	if !utf8.Valid(out) {
		return "", errors.New("invalid UTF-8 in ticket")
	}
	return string(out), nil
}

func (b *bits) finish() error {
	rest := len(b.data)*8 - b.position
	if rest >= 8 {
		return errors.New("trailing ticket data")
	}
	if rest > 0 {
		if padding, _ := b.read(rest); padding != 0 {
			return errors.New("trailing ticket data")
		}
	}
	return nil
}

func bitsFor(largest uint64) int {
	width := 0
	for ; largest > 0; largest >>= 1 {
		width++
	}
	return width
}

// integer is an int64 when it fits, else its decimal string, as the server writes it.
func integer(value *big.Int) any {
	if value.IsInt64() {
		return value.Int64()
	}
	return value.String()
}

func (b *bits) value(column TicketColumn) (any, error) {
	switch column.Type {
	case "bool":
		bit, err := b.read(1)
		return bit == 1, err
	case "int":
		if column.Min == nil || column.Max == nil {
			return nil, fmt.Errorf("%q has no bounds", column.Name)
		}
		offset, err := b.read(bitsFor(uint64(*column.Max - *column.Min)))
		if err != nil {
			return nil, err
		}
		if offset > uint64(*column.Max-*column.Min) {
			return nil, fmt.Errorf("%q outside its bounds", column.Name)
		}
		return *column.Min + int64(offset), nil
	case "nominal":
		index, err := b.read(bitsFor(uint64(len(column.Labels) - 1)))
		if err != nil {
			return nil, err
		}
		if index >= uint64(len(column.Labels)) {
			return nil, fmt.Errorf("%q has no such label", column.Name)
		}
		return column.Labels[index], nil
	case "float":
		return b.double()
	case "integer":
		zigzag, err := b.varint()
		if err != nil {
			return nil, err
		}
		value := new(big.Int).Rsh(zigzag, 1)
		if zigzag.Bit(0) == 1 {
			value.Add(value, big.NewInt(1)).Neg(value)
		}
		return integer(value), nil
	case "real":
		tag, err := b.read(2)
		if err != nil {
			return nil, err
		}
		switch tag {
		case 0:
			return b.double()
		case 1:
			return b.text()
		case 2:
			approximation, err := b.double()
			if err != nil {
				return nil, err
			}
			text, err := b.text()
			if err != nil {
				return nil, err
			}
			var exact any
			if err := json.Unmarshal([]byte(text), &exact); err != nil {
				return nil, err
			}
			envelope := map[string]any{"exact": exact, "approximation": nil}
			if !math.IsNaN(approximation) {
				envelope["approximation"] = approximation
			}
			return envelope, nil
		}
		return nil, fmt.Errorf("unknown real tag for %q", column.Name)
	}
	return nil, fmt.Errorf("unknown column type %q", column.Type)
}

// DecodeTicket returns the decision in ticket, as the proposal or recommendation the model made,
// read with the model's layout. It fails for a malformed ticket or one from another model.
func DecodeTicket(ticket string, layout *TicketLayout) (*Proposal, error) {
	if layout == nil {
		return nil, errors.New("this model makes no tickets")
	}
	if layout.Version != ticketVersion {
		return nil, fmt.Errorf("unsupported ticket layout version %d", layout.Version)
	}
	data, err := DecodeBase62(ticket)
	if err != nil {
		return nil, err
	}
	b := &bits{data: data}
	if version, err := b.read(8); err != nil || version != uint64(layout.Version) {
		return nil, errors.New("unsupported ticket version")
	}
	if check, err := b.read(16); err != nil || check != uint64(layout.Check) {
		return nil, errors.New("the ticket belongs to another model")
	}
	proposal := &Proposal{Values: map[string]any{}, Given: map[string]any{}}
	if flag, err := b.read(1); err != nil {
		return nil, err
	} else if flag == 1 {
		id, err := b.varint()
		if err != nil {
			return nil, err
		}
		if !id.IsInt64() {
			return nil, errors.New("oversized proposal identifier")
		}
		value := id.Int64()
		proposal.ID = &value
	}
	gave := map[string]bool{}
	for _, column := range layout.Columns {
		if column.Role == "chosen" {
			flag, err := b.read(1)
			if err != nil {
				return nil, err
			}
			gave[column.Name] = flag == 1
		}
	}
	inputs := map[string]any{}
	for _, column := range layout.Columns {
		value, err := b.value(column)
		if err != nil {
			return nil, err
		}
		switch {
		case column.Role == "value", column.Role == "chosen" && !gave[column.Name]:
			proposal.Values[column.Name] = value
		case column.Role == "given", column.Role == "chosen":
			proposal.Given[column.Name] = value
		case column.Role == "input":
			inputs[column.Name] = value
		default:
			return nil, fmt.Errorf("unknown column role %q", column.Role)
		}
	}
	if err := b.finish(); err != nil {
		return nil, err
	}
	if len(inputs) > 0 {
		proposal.Inputs = inputs
	}
	return proposal, nil
}
