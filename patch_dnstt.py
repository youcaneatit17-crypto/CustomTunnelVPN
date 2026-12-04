import re
import sys
from pathlib import Path

root = Path(sys.argv[1])

# 1. Tambah konstanta RRType NULL (10), DNSKEY (48), SVCB (64), HTTPS (65)
dns_go = root / "dns" / "dns.go"
txt = dns_go.read_text()
assert "RRTypeTXT = 16" in txt, "RRTypeTXT tidak ditemukan di dns/dns.go"
txt = txt.replace(
    "RRTypeTXT = 16",
    "RRTypeNULL   = 10\n\tRRTypeTXT    = 16\n\tRRTypeDNSKEY = 48\n\tRRTypeSVCB   = 64\n\tRRTypeHTTPS  = 65",
    1,
)
dns_go.write_text(txt)

# 2. Tambah flag package-level (-window, -qname, -edns0) & flag -type di dnstt-client/main.go
main_go = root / "dnstt-client" / "main.go"
txt = main_go.read_text()
assert "func main()" in txt, "func main() tidak ditemukan"
assert "flag.Parse()" in txt, "flag.Parse() tidak ditemukan"
assert "pconn = NewDNSPacketConn(pconn, remoteAddr, domain)" in txt, "NewDNSPacketConn call tidak ditemukan"

txt = txt.replace(
    "func main()",
    'var (\n\twindowSize = flag.Int("window", 512, "KCP window size")\n\tqnameLimit = flag.Int("qname", 0, "Max QNAME wire length (0=default)")\n\tedns0Limit = flag.Int("edns0", 0, "Max EDNS0 UDP payload size (0=default)")\n)\n\nfunc main()',
    1,
)
txt = txt.replace(
    "conn.SetWindowSize(turbotunnel.QueueSize/2, turbotunnel.QueueSize/2)",
    "w := *windowSize\n\tif w < 64 {\n\t\tw = 64\n\t}\n\tif w > 1024 {\n\t\tw = 1024\n\t}\n\tconn.SetNoDelay(1, 10, 2, 1)\n\tconn.SetACKNoDelay(true)\n\tconn.SetWindowSize(w, w)",
    1,
)
txt = txt.replace(
    "flag.Parse()",
    'dnsType := flag.String("type", "HTTPS", "DNS record type (NULL, TXT, SVCB, HTTPS, DNSKEY, AUTO)")\n\tflag.Parse()',
    1,
)
txt = txt.replace(
    "pconn = NewDNSPacketConn(pconn, remoteAddr, domain)",
    "pconn = NewDNSPacketConn(pconn, remoteAddr, domain, *dnsType, *edns0Limit, *qnameLimit)",
    1,
)
if "smuxConfig := smux.DefaultConfig()" in txt:
    txt = txt.replace(
        "smuxConfig := smux.DefaultConfig()",
        "smuxConfig := smux.DefaultConfig()\n\tsmuxConfig.MaxStreamBuffer = 1048576\n\tsmuxConfig.MaxReceiveBuffer = 8388608\n\tsmuxConfig.Version = 2",
        1,
    )
main_go.write_text(txt)

tt_c = root / "turbotunnel" / "consts.go"
if tt_c.exists():
    tt_c.write_text(re.sub(r"QueueSize\s*=\s*\d+", "QueueSize = 1024", tt_c.read_text(), 1))
cd_g = root / "dnstt-client" / "dns.go"
if cd_g.exists():
    c = cd_g.read_text()
    c = c.replace("const (", "var (", 1)
    c = re.sub(r"initPollDelay\s*=\s*[^\n]+", "initPollDelay = 5 * time.Millisecond", c, 1)
    c = re.sub(r"maxPollDelay\s*=\s*[^\n]+", "maxPollDelay = 1 * time.Second", c, 1)
    c = re.sub(r"pollLimit\s*=\s*\d+", "pollLimit = 256", c, 1)
    cd_g.write_text(c)


# 3. Patch query sender, EDNS0 size, QNAME cap & response parser di dnstt-client/dns.go
client_dns = root / "dnstt-client" / "dns.go"
txt = client_dns.read_text()

old_decode = """\tif answer.Type != dns.RRTypeTXT {
\t\t// We only support TYPE == TXT.
\t\treturn nil
\t}
\tpayload, err := dns.DecodeRDataTXT(answer.Data)
\tif err != nil {
\t\treturn nil
\t}

\treturn payload"""

assert old_decode in txt, "Blok DecodeRDataTXT tidak ditemukan di dnstt-client/dns.go"
assert "Type:  dns.RRTypeTXT," in txt, "Type: dns.RRTypeTXT tidak ditemukan di send()"

txt = txt.replace(
    '"bytes"',
    '"bytes"\n\t"strings"\n\t"sync/atomic"',
    1,
)
txt = txt.replace(
    "domain   dns.Name",
    "domain   dns.Name\n\trrTypes  []uint16\n\trrIdx    uint32\n\tedns0Sz  uint16",
    1,
)
txt = txt.replace(
    "func NewDNSPacketConn(transport net.PacketConn, addr net.Addr, domain dns.Name) *DNSPacketConn {",
    "func NewDNSPacketConn(transport net.PacketConn, addr net.Addr, domain dns.Name, dnsType string, edns0 int, qname int) *DNSPacketConn {\n\tsz := uint16(1200)\n\tif edns0 >= 512 && edns0 <= 1232 {\n\t\tsz = uint16(edns0)\n\t}\n\tif strings.EqualFold(strings.TrimSpace(dnsType), \"SMOOTH\") {\n\t\tinitPollDelay = 10 * time.Millisecond\n\t\tpollLimit = 144\n\t}",
    1,
)
txt = txt.replace(
    "dnsNameCapacity(domain)",
    "clampDNSCapacity(dnsNameCapacity(domain), domain, qname)",
    1,
)
txt = txt.replace(
    "domain:          domain,",
    "domain:          domain,\n\t\trrTypes:         parseDNSTypes(dnsType),\n\t\tedns0Sz:         sz,",
    1,
)
txt = txt.replace(old_decode, "\treturn extractDNSTTPayload(answer)", 1)
txt = txt.replace("Type:  dns.RRTypeTXT,", "Type:  c.nextRRType(),", 1)
txt = txt.replace("Class: 4096,", "Class: c.edns0Sz,", 1)

helper_code = """
func clampDNSCapacity(base int, domain dns.Name, qname int) int {
\tif qname >= 120 && qname < 255 {
\t\twireDomain := len(domain.String()) + 2
\t\tmaxEncoded := qname - wireDomain
\t\tif maxEncoded > 0 {
\t\t\tcm := (maxEncoded*5)/8 - 13
\t\t\tif cm >= 64 && cm < base {
\t\t\t\treturn cm
\t\t\t}
\t\t}
\t}
\treturn base
}

func parseDNSTypes(t string) []uint16 {
\tswitch strings.ToUpper(strings.TrimSpace(t)) {
\tcase "SMOOTH":
		return []uint16{dns.RRTypeHTTPS}
	case "MAX":
		return []uint16{dns.RRTypeNULL, dns.RRTypeHTTPS, dns.RRTypeSVCB, dns.RRTypeDNSKEY}
	case "AUTO":
\t\treturn []uint16{dns.RRTypeHTTPS, dns.RRTypeSVCB, dns.RRTypeDNSKEY, dns.RRTypeTXT}
\tcase "TXT":
\t\treturn []uint16{dns.RRTypeTXT}
\tcase "SVCB":
\t\treturn []uint16{dns.RRTypeSVCB}
\tcase "HTTPS":
\t\treturn []uint16{dns.RRTypeHTTPS}
\tcase "DNSKEY":
\t\treturn []uint16{dns.RRTypeDNSKEY}
\tdefault:
\t\treturn []uint16{dns.RRTypeNULL}
\t}
}

func (c *DNSPacketConn) nextRRType() uint16 {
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

func extractDNSTTPayload(answer dns.RR) []byte {
\tswitch answer.Type {
\tcase dns.RRTypeTXT:
\t\tpayload, err := dns.DecodeRDataTXT(answer.Data)
\t\tif err != nil {
\t\t\treturn nil
\t\t}
\t\treturn payload
\tcase dns.RRTypeNULL:
\t\treturn answer.Data
\tcase dns.RRTypeDNSKEY:
\t\traw := answer.Data
\t\tif len(raw) < 5 {
\t\t\treturn nil
\t\t}
\t\toff, ok := skipWireName(raw, 4)
\t\tif !ok || off > len(raw) {
\t\t\treturn nil
\t\t}
\t\treturn raw[off:]
\tcase dns.RRTypeSVCB, dns.RRTypeHTTPS:
\t\traw := answer.Data
\t\tif len(raw) < 4 {
\t\t\treturn nil
\t\t}
\t\toff, ok := skipWireName(raw, 2)
\t\tif !ok {
\t\t\treturn nil
\t\t}
\t\tfor off+4 <= len(raw) {
\t\t\tkey := binary.BigEndian.Uint16(raw[off : off+2])
\t\t\tvlen := int(binary.BigEndian.Uint16(raw[off+2 : off+4]))
\t\t\toff += 4
\t\t\tif off+vlen > len(raw) {
\t\t\t\treturn nil
\t\t\t}
\t\t\tif key == 0xff00 {
\t\t\t\tval := raw[off : off+vlen]
\t\t\t\tif len(val) >= 1 && val[0] == 0x01 {
\t\t\t\t\treturn val[1:]
\t\t\t\t}
\t\t\t\treturn val
\t\t\t}
\t\t\toff += vlen
\t\t}
\t\treturn nil
\tdefault:
\t\treturn nil
\t}
}
"""

client_dns.write_text(txt + "\n" + helper_code)
print("OK: patch_dnstt.py berhasil diterapkan ke", root)
