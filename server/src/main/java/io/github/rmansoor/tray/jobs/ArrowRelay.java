package io.github.rmansoor.tray.jobs;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.apache.arrow.flatbuf.Message;
import org.apache.arrow.flatbuf.MessageHeader;
import org.apache.arrow.flatbuf.RecordBatch;

/**
 * Reads an Arrow IPC stream (the streaming format, https://arrow.apache.org/docs/format/Columnar.html) one whole
 * message at a time, without decoding any value (CWDI-492). Tray relays a data service scan this way: it counts rows
 * and bytes, relays only whole messages, and, when the worker breaks off, ends the stream itself so the caller sees a
 * proper end followed by the error, never a short result that looks complete.
 */
final class ArrowRelay {

  /** The marker that starts each message since Arrow 0.15. */
  static final int CONTINUATION = 0xFFFFFFFF;
  /** The end-of-stream marker: a continuation and a zero length. */
  static final byte[] END_OF_STREAM = {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0, 0, 0, 0};
  /** A message's metadata (its flatbuffer header) is small; anything bigger is not a stream from a worker. */
  static final int MAX_METADATA = 1024 * 1024;

  /** One whole message, as its bytes. {@code rows} is the row count of a record batch, else 0. */
  record Piece(byte type, long rows, byte[] bytes) {
    boolean isSchema() {
      return type == MessageHeader.Schema;
    }

    boolean isBatch() {
      return type == MessageHeader.RecordBatch;
    }

    boolean isDictionary() {
      return type == MessageHeader.DictionaryBatch;
    }
  }

  /** The stream isn't an Arrow stream. */
  static final class NotArrow extends IOException {
    private static final long serialVersionUID = 1L;

    NotArrow(String message) {
      super(message);
    }
  }

  /** A message is bigger than allowed; carries how big it is. */
  static final class TooBig extends IOException {
    private static final long serialVersionUID = 1L;
    final long size;

    TooBig(long size) {
      super("message of " + size + " bytes");
      this.size = size;
    }
  }

  private final DataInputStream in;

  ArrowRelay(InputStream in) {
    this.in = new DataInputStream(in);
  }

  /**
   * The next message, or null at the end-of-stream marker.
   *
   * @param maxBytes the most bytes the whole message may have
   * @throws EOFException when the stream ends before the marker or inside a message
   */
  Piece next(long maxBytes) throws IOException {
    int first = Integer.reverseBytes(in.readInt());
    int length = first == CONTINUATION ? Integer.reverseBytes(in.readInt()) : first; // before 0.15: no marker
    if (length == 0) {
      return null;
    }
    if (length < 0 || length > MAX_METADATA || length % 8 != 0 && first == CONTINUATION) {
      throw new NotArrow("a message header of " + length + " bytes");
    }
    byte[] metadata = new byte[length];
    in.readFully(metadata);
    Message m;
    try {
      m = Message.getRootAsMessage(ByteBuffer.wrap(metadata).order(ByteOrder.LITTLE_ENDIAN));
    } catch (RuntimeException e) {
      throw new NotArrow("a message header that can't be read");
    }
    long body = m.bodyLength();
    byte type = m.headerType();
    if (body < 0 || type < MessageHeader.Schema || type > MessageHeader.Tensor) {
      throw new NotArrow("a message that isn't one");
    }
    int prefix = first == CONTINUATION ? 8 : 4;
    long size = prefix + (long) length + body;
    if (size > maxBytes || size > Integer.MAX_VALUE - 8) {
      throw new TooBig(size);
    }
    long rows = 0;
    if (type == MessageHeader.RecordBatch) {
      RecordBatch rb = (RecordBatch) m.header(new RecordBatch());
      rows = rb == null ? 0 : rb.length();
      if (rows < 0) {
        throw new NotArrow("a record batch with a negative length");
      }
    }
    byte[] bytes = new byte[(int) size];
    ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    if (first == CONTINUATION) {
      b.putInt(CONTINUATION);
    }
    b.putInt(length);
    b.put(metadata);
    in.readFully(bytes, prefix + length, (int) body);
    return new Piece(type, rows, bytes);
  }
}
