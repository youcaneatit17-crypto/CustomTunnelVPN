import re
import sys
from pathlib import Path

root = Path(sys.argv[1])

# 1. Tambah konstanta RRType DNSKEY (48), SVCB (64), HTTPS (65) di dns/dns.go
dns_go = root / "dns" / "dns.go"
txt = dns_go.read_text()
txt = re.sub(
    r'(RRTypeTXT\s+RRType\s*=\s*16)',
    r'\1\n\tRRTypeDNSKEY RRType = 48\n\tRRTypeSVCB   RRType = 64\n\tRRTypeHTTPS  RRType = 65',
    txt,
    count=1,
)
txt = re.sub(
    r'(case RRTypeTXT:\s*return "TXT")',
    r'\1\n\tcase RRTypeDNSKEY:\n\t\treturn "DNSKEY"\n\tcase RRTypeSVCB:\n\t\treturn "SVCB"\n\tcase RRTypeHTTPS:\n\t\treturn "HTTPS"',
    txt,
    count=1,
)
dns_go.write_text(txt)

# 2. Tambah flag -type dan KCP window 128 di dnstt-client/main.go
main_go = root / "dnstt-client" / "main.go"
txt = main_go.read_text()
txt = txt.replace(
    'flag.Parse()',
    'dnsType := flag.String("type", "NULL", "DNS record type (NULL, TXT, SVCB, HTTPS, DNSKEY, AUTO)")\n\tflag.Parse()',
    1,
)
txt = re.sub(
    r'NewDNSPacketConn\(([^)]+)\)',
    r'NewDNSPacketConn(\1, *dnsType)',
    txt,
    count=1,
)
txt = re.sub(r'SetWindowSize\(\s*32\s*,\s*32\s*\)', 'SetWindowSize(128, 128)', txt)
main_go.write_text(txt)

# 3. Patch query sender & response parser untuk SVCB, HTTPS, DNSKEY, NULL, TXT di dnstt-client/dns.go
client_dns = root / "dnstt-client" / "dns.go"
txt = client_dns.read_text()

txt = txt.replace(
    '"bytes"',
    '"bytes"\n\t"encoding/binary"\n\t"strings"\n\t"sync/atomic"',
    1,
)

txt = txt.replace(
    'domain     dns.Name',
    'domain     dns.Name\n\trrTypes    []dns.RRType\n\trrIdx      uint32',
    1,
)

txt = txt.replace(
    'func NewDNSPacketConn(transport net.PacketConn, addr net.Addr, domain dns.Name, mtu int) *DNSPacketConn {',
    'func NewDNSPacketConn(transport net.PacketConn, addr net.Addr, domain dns.Name, mtu int, dnsType string) *DNSPacketConn {',
    1,
)

txt = txt.replace(
    'domain:          domain,',
    'domain:          domain,\n\t\trrTypes:         parseDNSTypes(dnsType),',
    1,
)

txt = txt.replace(
    'Type:  dns.RRTypeTXT,',
    'Type:  c.nextRRType(),',
    1,
)

old_loop = """\t\tfor _, rr := range resp.Answer {
\t\t\tif rr.Type != dns.RRTypeTXT {
\t\t\t\tcontinue
\t\t\t}
\t\t\ttxt, ok := rr.Data.(dns.RDataTXT)
\t\t\tif !ok {
\t\t\t\tcontinue
\t\t\t}
\t\t\tpayload := bytes.Join(txt, nil)"""

new_loop = """\t\tfor _, rr := range resp.Answer {
\t\t\tpayload, ok := extractDNSTTPayload(rr)
\t\t\tif !ok {
\t\t\t\tcontinue
\t\t\t}"""

assert old_loop in txt, "Target loop di dnstt-client/dns.go tidak ditemukan"
txt = txt.replace(old_loop, new_loop, 1)

helper_code = """
var _ = bytes.MinRead

func parseDNSTypes(t string) []dns.RRType {
\tswitch strings.ToUpper(strings.TrimSpace(t)) {
\tcase "AUTO":
\t\treturn []dns.RRType{dns.RRTypeNULL, dns.RRTypeSVCB, dns.RRTypeHTTPS, dns.RRTypeDNSKEY, dns.RRTypeTXT}
\tcase "TXT":
\t\treturn []dns.RRType{dns.RRTypeTXT}
\tcase "SVCB":
\t\treturn []dns.RRType{dns.RRTypeSVCB}
\tcase "HTTPS":
\t\treturn []dns.RRType{dns.RRTypeHTTPS}
\tcase "DNSKEY":
\t\treturn []dns.RRType{dns.RRTypeDNSKEY}
\tdefault:
\t\treturn []dns.RRType{dns.RRTypeNULL}
\t}
}

func (c *DNSPacketConn) nextRRType() dns.RRType {
\tif len(c.rrTypes) == 0 {
\t\treturn dns.RRTypeNULL
\t}
\tidx := atomic.AddUint32(&c.rrIdx, 1) - 1
\treturn c.rrTypes[int(idx)%len(c.rrTypes)]
}

func skipWireName(b []byte, off int) (int, bool) {
\tfor off < len(b) {
\t\tl := int(b[off])
\t\toff++
\t\tif l == 0 {
\t\t\treturn off, true
\t\t}
\t\tif l&0xc0 == 0xc0 {
\t\t\tif off >= len(b) {
\t\t\t\treturn 0, false
\t\t\t}
\t\t\treturn off + 1, true
\t\t}
\t\toff += l
\t}
\treturn 0, false
}

func extractDNSTTPayload(rr dns.RR) ([]byte, bool) {
\tswitch rr.Type {
\tcase dns.RRTypeTXT:
\t\ttxt, ok := rr.Data.(dns.RDataTXT)
\t\tif !ok {
\t\t\treturn nil, false
\t\t}
\t\treturn bytes.Join(txt, nil), true
\tcase dns.RRTypeNULL:
\t\traw, ok := rr.Data.(dns.RDataUnknown)
\t\tif !ok {
\t\t\treturn nil, false
\t\t}
\t\treturn []byte(raw), true
\tcase dns.RRTypeDNSKEY:
\t\traw, ok := rr.Data.(dns.RDataUnknown)
\t\tif !ok || len(raw) < 5 {
\t\t\treturn nil, false
\t\t}
\t\toff, ok := skipWireName(raw, 4)
\t\tif !ok || off > len(raw) {
\t\t\treturn nil, false
\t\t}
\t\treturn []byte(raw[off:]), true
\tcase dns.RRTypeSVCB, dns.RRTypeHTTPS:
\t\traw, ok := rr.Data.(dns.RDataUnknown)
\t\tif !ok || len(raw) < 4 {
\t\t\treturn nil, false
\t\t}
\t\toff, ok := skipWireName(raw, 2)
\t\tif !ok {
\t\t\treturn nil, false
\t\t}
\t\tfor off+4 <= len(raw) {
\t\t\tkey := binary.BigEndian.Uint16(raw[off : off+2])
\t\t\tvlen := int(binary.BigEndian.Uint16(raw[off+2 : off+4]))
\t\t\toff += 4
\t\t\tif off+vlen > len(raw) {
\t\t\t\treturn nil, false
\t\t\t}
\t\t\tif key == 0xff00 {
\t\t\t\tval := raw[off : off+vlen]
\t\t\t\tif len(val) >= 1 && val[0] == 0x01 {
\t\t\t\t\treturn []byte(val[1:]), true
\t\t\t\t}
\t\t\t\treturn []byte(val), true
\t\t\t}
\t\t\toff += vlen
\t\t}
\t\treturn nil, false
\tdefault:
\t\treturn nil, false
\t}
}
"""

client_dns.write_text(txt + "\n" + helper_code)
print("patch_dnstt.py berhasil disiapkan")
