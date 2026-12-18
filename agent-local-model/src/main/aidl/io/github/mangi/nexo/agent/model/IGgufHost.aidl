package io.github.mangi.nexo.agent.model;
import io.github.mangi.nexo.agent.model.IGgufEngine;

interface IGgufHost {
    int pid();
    IGgufEngine openSession();
}
