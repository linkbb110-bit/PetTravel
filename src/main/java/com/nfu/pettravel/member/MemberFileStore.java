package com.nfu.pettravel.member;

import java.io.IOException;
import java.util.UUID;

interface MemberFileStore {
    void write(UUID key, byte[] content) throws IOException;
    byte[] read(UUID key, int length) throws IOException;

}
