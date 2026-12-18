package io.github.mangi.nexo.agent.model;

interface IGgufEvents {
    boolean progress(int percent);
    boolean piece(in byte[] utf8);
}
