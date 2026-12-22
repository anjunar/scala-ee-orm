import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.MethodHandleEntry;
import java.lang.classfile.constantpool.MethodTypeEntry;
import java.lang.classfile.constantpool.NameAndTypeEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.util.Optional;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Reads one class file with the JDK's Class-File API (build-time code): every class and every member it refers to. The
 * rules are {@code ReflectionScan}'s. After the reader of the siblings' forbidden-API scans, in Java for their reason: the
 * Scala 3.9 class-file reader fails on cyclic JDK-internal classes behind {@code ClassModel.methods()}.
 *
 * <p>The compiler reaches the field of a {@code lazy val} through a {@code VarHandle} it looks up by the field's name,
 * {@code <name>$lzy<n>}. Such a look-up is a {@code lazy val} and no reflection, so it is left out; any other use of
 * {@code MethodHandles.Lookup} is reported.
 */
public final class ClassFileScan {

    private static final String LOOKUP = "java/lang/invoke/MethodHandles$Lookup";
    private static final Pattern LAZY_FIELD = Pattern.compile(".*\\$lzy\\d+");

    private ClassFileScan() {}

    /** What a class file refers to: classes as {@code java/lang/Class}, members as {@code java/lang/Class.forName}. */
    public record Result(String className, SortedSet<String> references) {}

    public static Result read(byte[] bytes) {
        ClassModel model = ClassFile.of().parse(bytes);
        SortedSet<String> refs = new TreeSet<>();
        for (PoolEntry e : model.constantPool()) {
            if (e instanceof ClassEntry c) {
                String n = c.asInternalName();
                if (n.startsWith("[")) descriptor(n, refs); else refs.add(n);
            } else if (e instanceof MemberRefEntry m) {
                if (!m.owner().asInternalName().equals(LOOKUP)) refs.add(member(m));
                descriptor(m.type().stringValue(), refs);
            } else if (e instanceof MethodHandleEntry h) {
                refs.add(member(h.reference()));
            } else if (e instanceof NameAndTypeEntry nt) {
                descriptor(nt.type().stringValue(), refs);
            } else if (e instanceof MethodTypeEntry mt) {
                descriptor(mt.descriptor().stringValue(), refs);
            }
        }
        for (MethodModel m : model.methods()) {
            descriptor(m.methodType().stringValue(), refs);
            Optional<CodeModel> code = m.code();
            if (code.isPresent()) lookups(code.get(), refs);
        }
        for (FieldModel f : model.fields()) descriptor(f.fieldType().stringValue(), refs);
        return new Result(model.thisClass().asInternalName(), refs);
    }

    /** The calls of {@code MethodHandles.Lookup}, but for a lazy val's: the string before the call names its field. */
    private static void lookups(CodeModel code, SortedSet<String> out) {
        String text = "";
        for (CodeElement e : code) {
            if (e instanceof ConstantInstruction c && c.constantValue() instanceof String s) text = s;
            else if (e instanceof InvokeInstruction i && i.owner().asInternalName().equals(LOOKUP)) {
                boolean lazyVal = i.name().stringValue().equals("findVarHandle") && LAZY_FIELD.matcher(text).matches();
                if (!lazyVal) out.add(member(i.method()));
                text = "";
            }
        }
    }

    private static String member(MemberRefEntry m) {
        return m.owner().asInternalName() + "." + m.name().stringValue();
    }

    private static void descriptor(String d, SortedSet<String> out) {
        int i = d.indexOf('L');
        while (i >= 0) {
            int end = d.indexOf(';', i);
            if (end < 0) return;
            out.add(d.substring(i + 1, end));
            i = d.indexOf('L', end);
        }
    }
}
