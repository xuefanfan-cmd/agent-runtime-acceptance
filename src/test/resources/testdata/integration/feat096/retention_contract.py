"""Credential retention awaits a reviewed public observation contract (TBD-07)."""
from acceptance_policy import save_contract_block


def run(s, v, name, output):
    if not save_contract_block(name, output):
        raise ValueError('Retention contract adapter requires review before execution')
