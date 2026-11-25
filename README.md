# Athenahealth take home exercise 

My solution to athenahealth's take-home exercise: a **distributed workflow engine** written in Java.

The engine runs workflows made of steps that depend on each other. Independent steps run in parallel across several worker nodes. State survives restarts, and failed steps retry automatically with backoff. The system keeps working correctly when workers compete for the same step, crash mid-step, or lose their network connection.

- The assignment: [`docs/Take Home Distributed Systems Exercise - athenahealth.pdf`](docs/Take%20Home%20Distributed%20Systems%20Exercise%20-%20athenahealth.pdf)
- How I plan to build it: [`docs/PLAN.md`](docs/PLAN.md)

> Work in progress. Build and run instructions, architecture overview and usage examples will be added here as the implementation lands.
