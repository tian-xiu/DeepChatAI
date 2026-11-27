package android.text;
import java.util.*;
public class SpannableStringBuilder implements Spanned {
    private final StringBuilder sb = new StringBuilder();
    public static class SpanRec { public Object what; public int start, end, flags; }
    public final List<SpanRec> spans = new ArrayList<>();
    public SpannableStringBuilder append(CharSequence t) { sb.append(t); return this; }
    public SpannableStringBuilder append(String s) { sb.append(s); return this; }
    public SpannableStringBuilder append(char c) { sb.append(c); return this; }
    public void setSpan(Object what, int start, int end, int flags) {
        SpanRec r = new SpanRec(); r.what = what; r.start = start; r.end = end; r.flags = flags;
        spans.add(r);
    }
    public java.util.List<String> spanTypeNames() {
        java.util.List<String> names = new java.util.ArrayList<>();
        for (SpanRec r : spans) names.add(r.what.getClass().getSimpleName());
        return names;
    }
    public int length() { return sb.length(); }
    public char charAt(int i) { return sb.charAt(i); }
    public CharSequence subSequence(int s, int e) { return sb.subSequence(s, e); }
    public String toString() { return sb.toString(); }
}
