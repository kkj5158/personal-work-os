import { crc32 } from 'node:zlib';

// A small stored ZIP. File names are fixed, entries contain UTF-8 text only.
// Use the authenticated API receipt. Never accept a marker from a model or attachment.
export function implementationHandoff(receipt, mode, instruction) {
  const id = receipt?.goalId;
  if (!/^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/.test(id) ||
      receipt.handoff !== 'WQ-GOAL=' + id || !['ZIP', 'PROMPT'].includes(mode) ||
      !instruction?.trim() || instruction.length > 1000 || /WQ-GOAL|[\x00-\x1f]/i.test(instruction)) throw Error('VALIDATION');
  const prompt = receipt.handoff + '\n' + instruction;
  if (mode === 'PROMPT') return { prompt };
  const body = [], directory = [];
  let offset=0;
  for (const [name, value] of [['WQ-GOAL.txt',receipt.handoff+'\n'],['IMPLEMENTATION.txt',prompt+'\n']]) {
    const raw=Buffer.from(value), filename=Buffer.from(name), h=Buffer.alloc(30);
    h.writeUInt32LE(0x04034b50); h.writeUInt16LE(20,4); h.writeUInt16LE(0x800,6);
    h.writeUInt16LE(33,12); h.writeUInt32LE(crc32(raw),14);
    h.writeUInt32LE(raw.length,18); h.writeUInt32LE(raw.length,22); h.writeUInt16LE(filename.length,26);
    const d=Buffer.alloc(46);
    d.writeUInt32LE(0x02014b50); d.writeUInt16LE(20,4); h.copy(d,6,4); d.writeUInt32LE(offset,42);
    body.push(h,filename,raw); directory.push(d,filename);
    offset+=h.length+filename.length+raw.length;
  }
  const central=Buffer.concat(directory), end=Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50); end.writeUInt16LE(2,8); end.writeUInt16LE(2,10);
  end.writeUInt32LE(central.length,12); end.writeUInt32LE(offset,16);
  return {prompt,resource:{uri:'wq://handoff/'+id+'/IMPLEMENTATION.zip',mimeType:'application/zip',
    blob:Buffer.concat([...body,central,end]).toString('base64')}};
}
