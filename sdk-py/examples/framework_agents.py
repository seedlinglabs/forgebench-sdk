"""Run two separately governed agents in one process.

Set FORGEBENCH_BASE_URL, RESEARCHER_KEY, WRITER_KEY, CONVERSATION_ID.
python framework_agents.py langgraph  # or crewai
"""

import os
import sys
from uuid import uuid4

from forgebench.frameworks import AgentConnection


def main(framework):
    run = uuid4().hex
    connections = [
        AgentConnection(
            api_key=os.environ[key],
            base_url=os.environ["FORGEBENCH_BASE_URL"],
            session_id=os.environ["CONVERSATION_ID"],
            trace_id=run,
        )
        for key in ("RESEARCHER_KEY", "WRITER_KEY")
    ]
    model = os.environ.get("FORGEBENCH_MODEL", "mock-gpt")
    if framework == "langgraph":
        from typing import TypedDict

        from langgraph.graph import END, START, StateGraph

        class State(TypedDict):
            question: str
            answer: str

        researcher, writer = [c.langgraph_model(model) for c in connections]
        graph = StateGraph(State)
        graph.add_node(
            "researcher", lambda s: {"answer": researcher.invoke(s["question"]).content}
        )
        graph.add_node(
            "writer", lambda s: {"answer": writer.invoke(s["answer"]).content}
        )
        graph.add_edge(START, "researcher")
        graph.add_edge("researcher", "writer")
        graph.add_edge("writer", END)
        print(
            graph.compile().invoke(
                {"question": "Explain agent governance", "answer": ""}
            )["answer"]
        )
    elif framework == "crewai":
        from crewai import Agent, Crew, Task

        agents = [
            Agent(
                role=role,
                goal="Explain agent governance",
                backstory="You write clear explanations",
                llm=c.crewai_model(model),
                max_iter=2,
                allow_delegation=False,
            )
            for role, c in zip(("Researcher", "Writer"), connections)
        ]
        tasks = [
            Task(
                description="Explain agent governance",
                expected_output="A short explanation",
                agent=a,
            )
            for a in agents
        ]
        print(Crew(agents=agents, tasks=tasks, memory=False).kickoff().raw)
    else:
        raise ValueError("Choose langgraph or crewai")


if __name__ == "__main__":
    main(sys.argv[1])
