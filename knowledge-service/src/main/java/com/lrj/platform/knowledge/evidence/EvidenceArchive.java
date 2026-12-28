package com.lrj.platform.knowledge.evidence;

import com.lrj.platform.knowledge.EvidencePlan;
import com.lrj.platform.knowledge.lifecycle.ParsedDocument.Location;
import com.lrj.platform.knowledge.lifecycle.SourceLedger;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** v9 不可变证据对象。身份来自登记投影，外部请求只能指定已核验的子片序号。 */
public final class EvidenceArchive {
    private static final int WIDTH = 128, ROOT = 32*1024, PAGE = 64*1024, PACK = 256*1024;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private EvidenceArchive() {}

    /** 仅完整身份能解引用。对象路径只用身份摘要和内容摘要。 */
    public record Identity(String partition,String generation,String document,long version,
                           String revision,String profile,String artifact) {
        public Identity {
            for (String field : List.of(partition,generation,document,revision,artifact))
                if (field.isBlank() || field.length()>256 || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(field))
                    throw new IllegalArgumentException("invalid identity");
            if (version < 1 || !profile.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("invalid projection");
        }
        /** 完整身份对应的隔离地址，用于维护时逐件核对归属。 */
        public String scope() { return digest(JSON.writeValueAsBytes(this)); }
    }
    public record Ref(String hash,int size) {
        public Ref {
            if (!hash.matches("[0-9a-f]{64}") || size < 1 || size > PACK) throw new IllegalArgumentException("invalid reference");
        }
    }
    public record Published(Identity identity,Ref root) {}
    /** 保留实际抽取方式。无法逐词核实的 OCR 范围不参与精确证据。 */
    public record Entry(int unit,int from,int to,Location location,Integer row,Integer column,String text) {}
    public record Group(int id,List<Entry> entries) {
        public Group { entries = List.copyOf(entries); }
    }
    public record Selection(List<Group> groups,boolean partial) {
        public Selection { groups = List.copyOf(groups); }
    }

    /** 读端只具备按键获取能力。 */
    @FunctionalInterface public interface Reader {
        byte[] get(String scope,Ref ref) throws IOException;
    }
    /** 写入端必须禁止覆盖不同内容，重复相同对象时验证已有内容。 */
    @FunctionalInterface public interface Writer {
        void put(String scope,Ref ref,byte[] bytes) throws IOException;
    }
    /** 由调用服务对登记身份、视图、授权、范围和截止逐次复核。 */
    @FunctionalInterface public interface Guard {
        void verify(Published published);
    }

    private record Root(int schema,String scope,int count,List<Ref> pages) {}
    private record Page(String scope,int number,List<Ref> packs,List<List<Slot>> hits) {}
    private record Slot(int pack,int group) {}
    private record Bundle(String scope,List<Group> groups) {}

    /** 写入全部派生对象之后才返回根。该动作本身不改变文档可见性。 */
    public static Published write(Identity identity,EvidencePlan plan,Writer writer,Runnable checkpoint) throws IOException {
        int count = plan.chunks().size();
        if (count < 1 || count > 20_000) throw invalid();
        var output = new Output(identity.scope(),writer,checkpoint);
        var pages = new ArrayList<Ref>();
        var boundaries = new HashMap<Integer,UnitIndex>();
        for (int start=0; start<count; start+=WIDTH) {
            checkpoint.run();
            var packs = new ArrayList<Ref>();
            var hits = new ArrayList<List<Slot>>();
            var assigned = new HashMap<Integer,Slot>();
            var pending = new ArrayList<Group>();
            int bytes = 0;
            int slots = 0;
            for (int i=start; i<Math.min(count,start+WIDTH); i++) {
                var positions = new ArrayList<Slot>();
                for (int groupId : plan.chunks().get(i).evidence()) {
                    if (++slots > 4096) throw invalid();
                    var slot = assigned.get(groupId);
                    if (slot == null) {
                        var group = group(plan,groupId,boundaries);
                        int length = JSON.writeValueAsBytes(group).length + 1;
                        if (!pending.isEmpty() && bytes + length > PACK-256) {
                            packs.add(output.put(new Bundle(output.scope,pending),PACK));
                            pending.clear();
                            bytes = 0;
                        }
                        slot = new Slot(packs.size(),groupId);
                        assigned.put(groupId,slot);
                        pending.add(group);
                        bytes += length;
                    }
                    positions.add(slot);
                }
                hits.add(positions);
            }
            if (!pending.isEmpty()) packs.add(output.put(new Bundle(output.scope,pending),PACK));
            pages.add(output.put(new Page(output.scope,pages.size(),packs,hits),PAGE));
        }
        Ref root = output.put(new Root(1,output.scope,count,pages),ROOT);
        checkpoint.run();
        return new Published(identity,root);
    }

    /** 每个物理单元只扫描一次。CRLF 视作一个换行，区间末尾的换行仍归前行。 */
    private static final class UnitIndex {
        private final BitSet valid;
        private final int[] starts;
        UnitIndex(String source) {
            valid = SourceLedger.boundaries(source);
            var offsets = new java.util.ArrayList<Integer>();
            offsets.add(0);
            for (int i=0; i<source.length(); i++) {
                char ch = source.charAt(i);
                if (ch=='\r' && i+1<source.length() && source.charAt(i+1)=='\n') i++;
                if (ch=='\r' || ch=='\n') offsets.add(i+1);
            }
            starts = offsets.stream().mapToInt(Integer::intValue).toArray();
        }
        int line(int offset) {
            int found = Arrays.binarySearch(starts,offset);
            return found < 0 ? -found-2 : found;
        }
        Location locate(Location base,SourceLedger.Range range) {
            if (base.lineStart()==null) return base;
            return new Location(base.page(),base.rotation(),base.sheet(),base.paragraph(),base.table(),
                    base.rowStart(),base.rowEnd(),Math.addExact(base.lineStart(),line(range.from())),
                    Math.addExact(base.lineStart(),line(range.to()-1)),base.extractionMethod(),
                    base.nativeChars(),base.ocrChars(),base.ocrConfidence());
        }
    }

    /** 超长原句只登记不可用标志，不截成误导性证据。 */
    private static Group group(EvidencePlan plan,int id,Map<Integer,UnitIndex> boundaries) throws IOException {
        var ranges = plan.groups().get(id).required();
        if (ranges.size()>64) return new Group(id,List.of());
        var entries = new ArrayList<Entry>();
        var ledger = plan.ledger();
        long chars = ranges.size()-1;
        for (var r : ranges) {
            String original = ledger.text(r.unit());
            var index = boundaries.computeIfAbsent(r.unit(),ignored -> new UnitIndex(original));
            var valid = index.valid;
            if (r.from()<0 || r.to()<=r.from() || r.to()>original.length() || !valid.get(r.from()) || !valid.get(r.to()))
                throw invalid();
            var unit = ledger.units().get(r.unit());
            var block = ledger.document().blocks().get(unit.block());
            String method = block.location().extractionMethod();
            if (method!=null && !"native".equals(method)
                    || block.location().ocrChars()!=null && block.location().ocrChars()>0)
                return new Group(id,List.of());
            chars += r.to()-r.from();
            if (chars>8192) return new Group(id,List.of());
            var location=index.locate(block.location(),r);
            Integer row=unit.row()<0 ? null : block.rows().get(unit.row()).number();
            Integer column=unit.column()<0 ? null : unit.column()+1;
            var cell=plan.pdfCells().get(r);
            if (cell!=null) {
                row=cell.row();
                column=cell.column();
                location=new Location(location.page(),location.rotation(),location.sheet(),location.paragraph(),cell.table(),
                        row,row,location.lineStart(),location.lineEnd(),location.extractionMethod(),
                        location.nativeChars(),location.ocrChars(),location.ocrConfidence());
            }
            entries.add(new Entry(r.unit(),r.from(),r.to(),location,row,column,original.substring(r.from(),r.to())));
        }
        return new Group(id,entries);
    }

    /** 单请求共享对象数和字节上限；同组仅首次命中时纳入，失败不得返回已拼装的部分内容。 */
    public static Selection read(Published published,List<Integer> hits,Reader reader,Guard guard,
                                 int charLimit,int entryLimit) throws IOException {
        guard.verify(published);
        var input = new Input(published,reader,guard);
        var root = input.load(published.root,ROOT,Root.class);
        if (root.schema!=1 || !input.scope.equals(root.scope) || root.count<1 || root.count>20_000
                || root.pages.size()!=(root.count+WIDTH-1)/WIDTH) throw invalid();
        int chars = Math.min(16_384,charLimit), entries = Math.min(128,entryLimit);
        var selected = new ArrayList<Group>();
        var seen = new HashSet<Integer>();
        boolean partial = false;
        if (hits.size()>20_000) throw invalid();
        for (int hit : new LinkedHashSet<>(hits)) {
            if (hit<0 || hit>=root.count) throw invalid();
            int number = hit/WIDTH;
            var page = input.load(root.pages.get(number),PAGE,Page.class);
            if (!input.scope.equals(page.scope) || page.number!=number
                    || page.hits.size()!=Math.min(WIDTH,root.count-number*WIDTH)) throw invalid();
            var slots = page.hits.get(hit%WIDTH);
            if (slots.isEmpty()) partial = true;
            for (Slot slot : slots) {
                if (!seen.add(slot.group)) continue;
                if (slot.pack<0 || slot.pack>=page.packs.size()) throw invalid();
                var bundle = input.load(page.packs.get(slot.pack),PACK,Bundle.class);
                if (!input.scope.equals(bundle.scope)) throw invalid();
                var group = bundle.groups.stream().filter(g -> g.id==slot.group).findFirst()
                        .orElseThrow(EvidenceArchive::invalid);
                int count = group.entries.size();
                int length = count-1;
                for (var e : group.entries) {
                    if (e.unit<0 || e.from<0 || e.to<=e.from || e.to-e.from!=e.text.length() || e.location==null)
                        throw invalid();
                    length += e.text.length();
                }
                int cost = length + (selected.isEmpty() ? 0 : 1);
                if (count==0 || count>64 || length>8192 || count>entries || cost>chars) {
                    partial=true;
                    continue;
                }
                selected.add(group);
                chars-=cost;
                entries-=count;
            }
        }
        guard.verify(published);
        return new Selection(selected,partial);
    }

    private static final class Output {
        private final String scope;
        private final Writer writer;
        private final Runnable checkpoint;
        private int remaining = 32*1024*1024;
        Output(String scope,Writer writer,Runnable checkpoint) {
            this.scope=scope;
            this.writer=writer;
            this.checkpoint=checkpoint;
        }
        Ref put(Object object,int limit) throws IOException {
            byte[] bytes = JSON.writeValueAsBytes(object);
            if (bytes.length>limit || bytes.length>remaining) throw invalid();
            remaining -= bytes.length;
            var ref = new Ref(digest(bytes),bytes.length);
            checkpoint.run();
            writer.put(scope,ref,bytes);
            checkpoint.run();
            return ref;
        }
    }

    private static final class Input {
        private final Map<Ref,Object> cache = new HashMap<>();
        private final Published published;
        private final String scope;
        private final Reader reader;
        private final Guard guard;
        private int remaining = 2*1024*1024;
        Input(Published published,Reader reader,Guard guard) {
            this.published=published;
            this.scope=published.identity.scope();
            this.reader=reader;
            this.guard=guard;
        }
        <T> T load(Ref ref,int limit,Class<T> type) throws IOException {
            if (ref.size>limit) throw invalid();
            if (cache.containsKey(ref)) return type.cast(cache.get(ref));
            if (remaining<ref.size || cache.size()>=32) throw new IOException("EVIDENCE_READ_LIMIT");
            remaining-=ref.size;
            guard.verify(published);
            byte[] bytes = reader.get(scope,ref);
            guard.verify(published);
            if (bytes.length!=ref.size || !digest(bytes).equals(ref.hash)) throw invalid();
            T value;
            try { value = JSON.readValue(bytes,type); }
            catch (tools.jackson.core.JacksonException malformed) { throw invalid(); }
            cache.put(ref,value);
            return value;
        }
    }

    static String digest(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static IOException invalid() { return new IOException("EVIDENCE_INTEGRITY"); }
}
