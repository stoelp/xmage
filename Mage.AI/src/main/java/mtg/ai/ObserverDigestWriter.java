package mtg.ai;

import java.io.IOException;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** Thread-confined sink for the existing canonical JSON stream. */
final class ObserverDigestWriter extends Writer {
    private static final int CHUNK=8192;
    private static final ThreadLocal<ObserverDigestWriter> LOCAL=ThreadLocal.withInitial(ObserverDigestWriter::new);
    private static final HexFormat HEX=HexFormat.of();
    private final char[] chars=new char[CHUNK];
    private final CharBuffer input=CharBuffer.wrap(chars);
    // UTF-8 takes at most three bytes per UTF-16 code unit.
    private final ByteBuffer output=ByteBuffer.allocate(3*CHUNK);
    private final java.nio.charset.CharsetEncoder encoder=StandardCharsets.UTF_8.newEncoder()
        .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
    private final MessageDigest digest=newDigest();
    private int size;
    private boolean inUse;

    private ObserverDigestWriter() {}

    private static MessageDigest newDigest() {
        try {return MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException impossible) {throw new IllegalStateException(impossible);}
    }

    static ObserverDigestWriter acquire() {
        var writer=LOCAL.get();
        // Keep a nested serialization from resetting an outer digest.
        if(writer.inUse) writer=new ObserverDigestWriter();
        writer.inUse=true;
        return writer;
    }

    String finishDigest() {return HEX.formatHex(digest.digest());}

    void release() {
        size=0;
        encoder.reset();digest.reset();
        inUse=false;
    }

    @Override public void write(int ch) throws IOException {
        if(size==CHUNK) drain(false);
        chars[size++]=(char)ch;
    }

    @Override public void write(String text,int offset,int length) throws IOException {
        Objects.checkFromIndexSize(offset,length,text.length());
        while(length>0) {
            if(size==CHUNK) drain(false);
            int count=Math.min(length,CHUNK-size);
            text.getChars(offset,offset+count,chars,size);
            size+=count;offset+=count;length-=count;
        }
    }

    @Override public void write(char[] text,int offset,int length) throws IOException {
        Objects.checkFromIndexSize(offset,length,text.length);
        while(length>0) {
            if(size==CHUNK) drain(false);
            int count=Math.min(length,CHUNK-size);
            System.arraycopy(text,offset,chars,size,count);
            size+=count;offset+=count;length-=count;
        }
    }

    @Override public Writer append(CharSequence text,int start,int end) throws IOException {
        if(text instanceof String value) {write(value,start,end-start);return this;}
        return super.append(text,start,end);
    }

    @Override public void flush() throws IOException {if(size!=0) drain(false);}
    @Override public void close() throws IOException {drain(true);}

    private void drain(boolean end) throws IOException {
        input.position(0).limit(size);
        output.clear();
        var result=encoder.encode(input,output,end);
        if(!result.isUnderflow()) result.throwException();
        if(end) {
            result=encoder.flush(output);
            if(!result.isUnderflow()) result.throwException();
        }
        digest.update(output.array(),0,output.position());
        // A high surrogate at the chunk boundary belongs to the next chunk.
        size=input.remaining();
        if(size!=0) chars[0]=input.get();
    }
}
